package com.tokenhub.service;

import com.tokenhub.common.BusinessException;
import com.tokenhub.common.LedgerType;
import com.tokenhub.common.ModelRequestStatus;
import com.tokenhub.common.ProviderCostStatus;
import com.tokenhub.config.BillingProperties;
import com.tokenhub.entity.ModelRequest;
import com.tokenhub.entity.TokenLedger;
import com.tokenhub.entity.TokenWallet;
import com.tokenhub.mapper.ModelRequestMapper;
import com.tokenhub.mapper.TokenLedgerMapper;
import com.tokenhub.mapper.TokenWalletMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Objects;

@Service
public class TokenReservationService {
    private final ModelRequestMapper requests;
    private final TokenWalletMapper wallets;
    private final TokenLedgerMapper ledgers;
    private final BillingProperties billing;

    public TokenReservationService(ModelRequestMapper requests, TokenWalletMapper wallets,
                                   TokenLedgerMapper ledgers, BillingProperties billing) {
        this.requests = requests;
        this.wallets = wallets;
        this.ledgers = ledgers;
        this.billing = billing;
    }

    @Transactional
    public void freeze(ModelRequest request) {
        if (request.isStreaming()) {
            if (billing.getStreamTimeoutSeconds() <= 0) {
                throw new IllegalStateException("stream timeout must be positive");
            }
            request.setStreamDeadlineAt(LocalDateTime.now().plusSeconds(billing.getStreamTimeoutSeconds()));
        }
        requests.insert(request);
        if (wallets.findByUserAndModel(request.getUserId(), request.getModelCode()) == null) {
            wallets.createIfAbsent(request.getUserId(), request.getModelCode());
        }
        TokenWallet wallet = lockWallet(request);
        long amount = request.getReservedTokens();
        long available = wallet.getAvailableToken() - amount;
        if (available < -billing.getCreditLimit()) {
            throw new BusinessException("CREDIT_LIMIT_EXCEEDED", "token credit limit exceeded",
                    HttpStatus.PAYMENT_REQUIRED);
        }
        wallets.setBalances(wallet.getId(), available, wallet.getFrozenToken() + amount);
        request.setReservationActive(true);
    }

    @Transactional
    public boolean finish(ModelRequest request) {
        if (request.isStreaming()) {
            ModelRequest persisted = requests.lockByRequestId(request.getRequestId());
            if (persisted == null || persisted.getStatus() != ModelRequestStatus.PROCESSING) return false;
            if (persisted.getProviderCostStatus() == ProviderCostStatus.KNOWN) {
                request.setInputTokens(persisted.getInputTokens());
                request.setOutputTokens(persisted.getOutputTokens());
                request.setTotalTokens(persisted.getTotalTokens());
                request.setProviderCostStatus(ProviderCostStatus.KNOWN);
            } else if (request.getStatus() != ModelRequestStatus.SUCCESS) {
                request.setInputTokens(null);
                request.setOutputTokens(null);
                request.setTotalTokens(null);
            }
        }
        return finishInTransaction(request);
    }

    private boolean finishInTransaction(ModelRequest request) {
        if (requests.finish(request) == 0) return false;
        // Old in-flight rows need reconciliation using the old reservation records.
        if (!request.isReservationActive()) return true;

        TokenWallet wallet = lockWallet(request);
        long reserved = request.getReservedTokens();
        long frozen = wallet.getFrozenToken() - reserved;
        if (frozen < 0) throw new IllegalStateException("wallet reservation is missing");

        long before = wallet.getAvailableToken() + reserved;
        boolean charge = request.getStatus() == ModelRequestStatus.SUCCESS
                || (request.isStreaming() && request.getProviderCostStatus() == ProviderCostStatus.KNOWN);
        long available = charge ? Math.subtractExact(before, request.getTotalTokens()) : before;
        wallets.setBalances(wallet.getId(), available, frozen);
        if (charge) {
            writeLedger(request, before, available, frozen);
        }
        return true;
    }

    @Transactional
    public void expire(String requestId) {
        ModelRequest request = requests.lockByRequestId(requestId);
        if (request == null || request.getStatus() != ModelRequestStatus.PROCESSING) return;
        if (request.isStreaming() && request.getStreamDeadlineAt().isAfter(LocalDateTime.now())) return;
        request.setStatus(request.isReservationActive() && request.getProviderCode() == null
                ? ModelRequestStatus.FAILED : ModelRequestStatus.BILLING_UNKNOWN);
        if (request.getProviderCostStatus() != ProviderCostStatus.KNOWN) {
            request.setProviderCostStatus(ProviderCostStatus.UNKNOWN);
        }
        finishInTransaction(request);
    }

    @Transactional
    public boolean checkpointStreamUsage(String requestId, long promptTokens, long completionTokens) {
        long totalTokens = checkedTotal(promptTokens, completionTokens);
        ModelRequest request = requests.lockByRequestId(requestId);
        if (request == null) return false;
        if (request.isStreaming() && request.getTotalTokens() != null) {
            return Objects.equals(request.getInputTokens(), promptTokens)
                    && Objects.equals(request.getOutputTokens(), completionTokens);
        }
        setUsage(request, promptTokens, completionTokens, totalTokens);
        return requests.checkpointStreamUsage(request) == 1 || requests.checkpointReleasedStreamUsage(request) == 1;
    }

    @Transactional
    public boolean reconcileStreamUsage(String requestId, long promptTokens, long completionTokens) {
        long totalTokens = checkedTotal(promptTokens, completionTokens);
        ModelRequest request = requests.lockByRequestId(requestId);
        if (request == null) return false;
        setUsage(request, promptTokens, completionTokens, totalTokens);
        return reconcileLockedStreamUsage(request);
    }

    private static long checkedTotal(long promptTokens, long completionTokens) {
        if (promptTokens < 0 || completionTokens < 0) {
            throw new IllegalArgumentException("negative provider usage");
        }
        return Math.addExact(promptTokens, completionTokens);
    }

    private static void setUsage(ModelRequest request, long promptTokens, long completionTokens, long totalTokens) {
        request.setInputTokens(promptTokens);
        request.setOutputTokens(completionTokens);
        request.setTotalTokens(totalTokens);
    }

    private boolean reconcileLockedStreamUsage(ModelRequest request) {
        if (requests.reconcileStreamUsage(request) != 1) return false;

        // Unknown streams already released their reservation. Charge the settled usage once.
        TokenWallet wallet = lockWallet(request);
        long before = wallet.getAvailableToken();
        long available = Math.subtractExact(before, request.getTotalTokens());
        wallets.setBalances(wallet.getId(), available, wallet.getFrozenToken());
        writeLedger(request, before, available, wallet.getFrozenToken());
        return true;
    }

    private TokenWallet lockWallet(ModelRequest request) {
        TokenWallet wallet = wallets.lockByUserAndModel(request.getUserId(), request.getModelCode());
        if (wallet == null) throw new IllegalStateException("wallet missing");
        return wallet;
    }

    private void writeLedger(ModelRequest request, long before, long available, long otherFrozen) {
        TokenLedger ledger = new TokenLedger();
        ledger.setUserId(request.getUserId());
        ledger.setModelCode(request.getModelCode());
        ledger.setBizId("MODEL_CONSUME_" + request.getRequestId());
        ledger.setType(LedgerType.CONSUME);
        ledger.setAmount(-request.getTotalTokens());
        ledger.setBalanceBefore(before);
        ledger.setBalanceAfter(available);
        // Outstanding freezes reduce availability but are not settled debt.
        long floor = -billing.getCreditLimit();
        long settledBefore = before + otherFrozen;
        long settledAfter = available + otherFrozen;
        long addedDebt = Math.max(0, Math.min(floor, settledBefore) - settledAfter);
        ledger.setRemark(addedDebt == 0 ? "model request" : "model request; credit overage=" + addedDebt);
        if (ledgers.insertIgnore(ledger) != 1) {
            throw new IllegalStateException("model consumption ledger already exists");
        }
    }
}
