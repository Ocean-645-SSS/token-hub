package com.tokenhub.service;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tokenhub.common.BusinessException;
import com.tokenhub.common.ModelRequestStatus;
import com.tokenhub.common.ProviderCostStatus;
import com.tokenhub.config.BillingProperties;
import com.tokenhub.config.ModelProperties;
import com.tokenhub.dto.ChatCompletionRequest;
import com.tokenhub.entity.ApiKey;
import com.tokenhub.entity.ModelRequest;
import com.tokenhub.mapper.ModelRequestMapper;
import com.tokenhub.mapper.UserMapper;
import com.tokenhub.model.ModelProvider;
import com.tokenhub.model.ModelProviderException;
import com.tokenhub.routing.CircuitBreaker;
import com.tokenhub.routing.ProviderEntry;
import com.tokenhub.routing.ProviderRouter;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
@Service
public class ChatCompletionService {
    private static final Pattern TEXT_PARTS = Pattern.compile(
            "(?<word>[A-Za-z]+(?:['’][A-Za-z]+)*)|(?<han>\\p{IsHan})|[^\\p{IsWhite_Space}]");

    private final ApiKeyService keys;
    private final ApiKeyRateLimiter limiter;
    private final ModelRequestMapper requests;
    private final TokenReservationService reservations;
    private final UserMapper users;
    private final ProviderRouter router;
    private final BillingProperties billing;
    private final ModelProperties model;
    private final ObjectMapper json;

    public ChatCompletionService(ApiKeyService keys, ApiKeyRateLimiter limiter, ModelRequestMapper requests,
                                 TokenReservationService reservations, UserMapper users, ProviderRouter router,
                                 BillingProperties billing, ModelProperties model, ObjectMapper json) {
        this.keys = keys;
        this.limiter = limiter;
        this.requests = requests;
        this.reservations = reservations;
        this.users = users;
        this.router = router;
        this.billing = billing;
        this.model = model;
        this.json = json;
    }

    public Map<String, Object> complete(String authorization, String idempotencyKey, ChatCompletionRequest input) {
        ApiKey key = authorize(authorization, idempotencyKey, input);
        long reserved = estimate(input);
        ModelRequest prior = requests.findByRequestId(idempotencyKey);
        if (prior != null) return prior(prior, key, input);

        ModelRequest request = new ModelRequest();
        request.setRequestId(idempotencyKey);
        request.setUserId(key.getUserId());
        request.setApiKeyId(key.getId());
        request.setModelCode(input.model());
        request.setReservedTokens(reserved);
        request.setStatus(ModelRequestStatus.PROCESSING);
        request.setRetryCount(0);
        request.setRequestFingerprint(fingerprint(input));
        try {
            reservations.freeze(request);
        } catch (DuplicateKeyException e) {
            ModelRequest existing = requests.findByRequestId(idempotencyKey);
            if (existing == null) throw e;
            return prior(existing, key, input);
        }
        ModelProvider.ProviderResponse response;
        try {
            response = callWithFailover(input, request, ModelProvider::complete, () -> false);
        } catch (ModelProviderException e) {
            if (e.outcomeUnknown()) {
                finish(request, ModelRequestStatus.BILLING_UNKNOWN, null, null);
                throw billingUnknown();
            }
            finish(request, ModelRequestStatus.FAILED, null, null);
            if (e.clientInputInvalid()) {
                throw new BusinessException("INVALID_REQUEST", e.getMessage(), HttpStatus.BAD_REQUEST);
            }
            throw new BusinessException("MODEL_TEMPORARILY_UNAVAILABLE", "model provider unavailable",
                    HttpStatus.SERVICE_UNAVAILABLE);
        }

        if (response.totalTokens() == null || response.totalTokens() < 0) {
            finish(request, ModelRequestStatus.BILLING_UNKNOWN, response, null);
            throw billingUnknown();
        }
        String result;
        try {
            result = json.writeValueAsString(response.body());
        } catch (JsonProcessingException e) {
            finish(request, ModelRequestStatus.BILLING_UNKNOWN, response, null);
            throw billingUnknown();
        }
        if (!finish(request, ModelRequestStatus.SUCCESS, response, result)) throw billingUnknown();
        return response.body();
    }

    public ModelProvider.StreamUsage stream(String authorization, String idempotencyKey, ChatCompletionRequest input,
                                            ModelProvider.StreamSink sink) {
        ApiKey key = authorize(authorization, idempotencyKey, input);
        long reserved = estimate(input);
        String fingerprint = fingerprint(input);
        ModelRequest prior = requests.findByRequestId(idempotencyKey);
        if (prior != null) throw streamingReplay(prior, key, fingerprint);

        ModelRequest request = new ModelRequest();
        request.setRequestId(idempotencyKey);
        request.setApiKeyId(key.getId());
        request.setUserId(key.getUserId());
        request.setModelCode(input.model());
        request.setStatus(ModelRequestStatus.PROCESSING);
        request.setReservedTokens(reserved);
        request.setRetryCount(0);
        request.setStreaming(true);
        request.setRequestFingerprint(fingerprint);
        try {
            reservations.freeze(request);
        } catch (DuplicateKeyException duplicate) {
            ModelRequest existing = requests.findByRequestId(idempotencyKey);
            if (existing == null) throw duplicate;
            throw streamingReplay(existing, key, fingerprint);
        }

        var emitted = new java.util.concurrent.atomic.AtomicBoolean();
        var disconnected = new java.util.concurrent.atomic.AtomicReference<java.io.IOException>();
        var responseIdRecorded = new java.util.concurrent.atomic.AtomicBoolean();
        var checkpointed = new java.util.concurrent.atomic.AtomicBoolean();
        long started = System.nanoTime();
        long timeout = java.util.concurrent.TimeUnit.SECONDS.toNanos(billing.getStreamTimeoutSeconds());
        ModelProvider.StreamSink downstream = new ModelProvider.StreamSink() {
            @Override public void checkActive() throws java.io.IOException {
                if (System.nanoTime() - started >= timeout) throw new java.io.IOException("stream deadline exceeded");
            }

            @Override public void finalUsage(ModelProvider.StreamUsage usage) {
                if (validUsage(usage)) {
                    checkpointUsage(request, usage);
                    checkpointed.set(true);
                }
            }

            @Override public void chunk(Map<String, Object> chunk) {
                if (chunk.get("id") instanceof String responseId && !responseId.isBlank()
                        && responseId.length() <= 255 && responseIdRecorded.compareAndSet(false, true)) {
                    requests.recordStreamResponseId(request.getRequestId(), responseId);
                }
                if (disconnected.get() != null) return;
                emitted.set(true);
                try {
                    sink.chunk(chunk);
                } catch (java.io.IOException closed) {
                    // Drain upstream until final usage or deadline even if the HTTP client disconnected.
                    disconnected.set(closed);
                }
            }
        };
        ModelProvider.StreamUsage usage;
        try {
            usage = callWithFailover(input, request, (provider, upstream) -> provider.stream(upstream, downstream),
                    emitted::get);
        } catch (ModelProvider.StreamWriteException e) {
            if (validUsage(e.usage())) settleStream(request, e.usage(), ModelRequestStatus.BILLING_UNKNOWN, checkpointed.get());
            else finish(request, ModelRequestStatus.BILLING_UNKNOWN, null, null);
            throw e;
        } catch (ModelProviderException e) {
            if (e instanceof ModelProvider.StreamInterruptedException interrupted && validUsage(interrupted.usage())) {
                settleStream(request, interrupted.usage(), ModelRequestStatus.BILLING_UNKNOWN, checkpointed.get());
            } else {
                finish(request, emitted.get() || e.outcomeUnknown()
                        ? ModelRequestStatus.BILLING_UNKNOWN : ModelRequestStatus.FAILED, null, null);
            }
            if (emitted.get() || e.outcomeUnknown()) throw billingUnknown();
            throw new BusinessException(e.clientInputInvalid() ? "INVALID_REQUEST" : "MODEL_TEMPORARILY_UNAVAILABLE",
                    "model provider rejected the stream",
                    e.clientInputInvalid() ? HttpStatus.BAD_REQUEST : HttpStatus.SERVICE_UNAVAILABLE);
        }

        if (!validUsage(usage)) {
            finish(request, ModelRequestStatus.BILLING_UNKNOWN, null, null);
            throw billingUnknown();
        }
        settleStream(request, usage, ModelRequestStatus.SUCCESS, checkpointed.get());
        if (disconnected.get() != null) throw new ModelProvider.StreamWriteException(disconnected.get(), usage);
        return usage;
    }

    private void checkpointUsage(ModelRequest request, ModelProvider.StreamUsage usage) {
        if (!reservations.checkpointStreamUsage(request.getRequestId(), usage.promptTokens(), usage.completionTokens())) {
            throw billingUnknown();
        }
    }

    private void settleStream(ModelRequest request, ModelProvider.StreamUsage usage,
                              ModelRequestStatus status, boolean checkpointed) {
        if (!checkpointed) checkpointUsage(request, usage);
        var response = new ModelProvider.ProviderResponse(Map.of(), usage.promptTokens(), usage.completionTokens(),
                usage.totalTokens());
        if (!finish(request, status, response, null)) {
            reservations.reconcileStreamUsage(request.getRequestId(), usage.promptTokens(), usage.completionTokens());
            ModelRequest saved = requests.findByRequestId(request.getRequestId());
            if (saved == null || saved.getProviderCostStatus() != ProviderCostStatus.KNOWN
                    || !Objects.equals(saved.getInputTokens(), usage.promptTokens())
                    || !Objects.equals(saved.getOutputTokens(), usage.completionTokens())
                    || saved.getStatus() == ModelRequestStatus.PROCESSING) {
                throw billingUnknown();
            }
        }
    }

    private static boolean validUsage(ModelProvider.StreamUsage usage) {
        return usage != null && usage.promptTokens() != null && usage.completionTokens() != null
                && usage.totalTokens() != null && usage.promptTokens() >= 0 && usage.completionTokens() >= 0
                && usage.totalTokens() >= usage.promptTokens()
                && usage.totalTokens() - usage.promptTokens() == usage.completionTokens();
    }

    private BusinessException streamingReplay(ModelRequest prior, ApiKey key, String fingerprint) {
        if (prior.isStreaming() && Objects.equals(prior.getApiKeyId(), key.getId())
                && Objects.equals(prior.getRequestFingerprint(), fingerprint)) {
            return switch (prior.getStatus()) {
                case BILLING_UNKNOWN -> billingUnknown();
                case PROCESSING -> new BusinessException("REQUEST_PROCESSING", "request is processing", HttpStatus.CONFLICT);
                case SUCCESS -> new BusinessException("STREAM_ALREADY_COMPLETED", "stream already completed", HttpStatus.CONFLICT);
                case FAILED -> new BusinessException("IDEMPOTENCY_KEY_REUSE", "failed request requires a new key", HttpStatus.CONFLICT);
            };
        }
        return new BusinessException("IDEMPOTENCY_KEY_REUSE", "Idempotency-Key is already in use", HttpStatus.CONFLICT);
    }

    private String fingerprint(ChatCompletionRequest input) {
        try {
            byte[] bytes = json.writer().with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsBytes(java.util.Arrays.asList(input.model(), input.messages(), effectiveMaxTokens(input),
                            Boolean.TRUE.equals(input.stream()), input.tools(), input.includeStreamUsage()));
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("cannot fingerprint model request", exception);
        }
    }

    private ApiKey authorize(String authorization, String idempotencyKey, ChatCompletionRequest input) {
        ApiKey key = keys.authenticate(bearer(authorization));
        var user = users.findById(key.getUserId());
        if (user == null || user.getStatus() != 1) {
            throw new BusinessException("ACCOUNT_SUSPENDED", "account is suspended", HttpStatus.FORBIDDEN);
        }
        limiter.check(key.getId());
        validate(input, key, idempotencyKey);
        return key;
    }

    private <T> T callWithFailover(ChatCompletionRequest input, ModelRequest request,
                                   java.util.function.BiFunction<ModelProvider, ChatCompletionRequest, T> invoke,
                                   java.util.function.BooleanSupplier emitted) {
        ModelProviderException last = null;
        for (ProviderEntry entry : router.routeOrder(input.model())) {
            CircuitBreaker.Permit permit = entry.breaker().acquire();
            if (permit == null) continue;
            var outcome = CircuitBreaker.Outcome.NEUTRAL;
            try {
                ChatCompletionRequest upstream = input.withModelAndMaxTokens(entry.upstreamModel(input.model()),
                        effectiveMaxTokens(input));
                long start = System.nanoTime();
                var response = callProviderWithRetry(entry, upstream, request, permit.probe(), invoke, emitted);
                entry.recordLatencyMillis((System.nanoTime() - start) / 1_000_000L);
                outcome = CircuitBreaker.Outcome.SUCCESS;
                return response;
            } catch (ModelProviderException e) {
                last = e;
                if (e.countsAgainstBreaker()) outcome = CircuitBreaker.Outcome.FAILURE;
                if (emitted.getAsBoolean() || !e.allowsFailover() || Thread.currentThread().isInterrupted()) throw e;
            } finally {
                permit.complete(outcome);
            }
        }
        if (last != null) throw last;
        throw new ModelProviderException("all providers unavailable", false, null);
    }

    private <T> T callProviderWithRetry(ProviderEntry entry, ChatCompletionRequest input, ModelRequest request,
                                        boolean probe, java.util.function.BiFunction<ModelProvider, ChatCompletionRequest, T> invoke,
                                        java.util.function.BooleanSupplier emitted) {
        int maxAttempts = probe ? 1 : Math.max(1, model.getMaxAttempts());
        for (int attempt = 1; ; attempt++) {
            if (request.getProviderCode() != null) request.setRetryCount(request.getRetryCount() + 1);
            request.setProviderCode(entry.code());
            if (requests.recordAttempt(request) == 0) throw billingUnknown();
            try {
                return invoke.apply(entry.provider(), input);
            } catch (ModelProviderException e) {
                if (emitted.getAsBoolean() || !e.retryable() || attempt >= maxAttempts) throw e;
                try {
                    Thread.sleep(attempt == 1 ? 200 : 500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private boolean finish(ModelRequest request, ModelRequestStatus status,
                           ModelProvider.ProviderResponse response, String result) {
        request.setStatus(status);
        request.setInputTokens(response == null ? null : response.promptTokens());
        request.setOutputTokens(response == null ? null : response.completionTokens());
        request.setTotalTokens(response == null || response.totalTokens() == null || response.totalTokens() < 0
                ? null : response.totalTokens());
        request.setProviderCostStatus(status == ModelRequestStatus.SUCCESS
                ? ProviderCostStatus.KNOWN : ProviderCostStatus.UNKNOWN);
        request.setResultReference(result);
        return reservations.finish(request);
    }

    private static BusinessException billingUnknown() {
        return new BusinessException("BILLING_UNKNOWN", "request has unknown billing", HttpStatus.BAD_GATEWAY);
    }
    private Map<String, Object> prior(ModelRequest request, ApiKey key, ChatCompletionRequest input) {
        if (request.isStreaming() || !Objects.equals(request.getApiKeyId(), key.getId())
                || request.getRequestFingerprint() != null && !request.getRequestFingerprint().equals(fingerprint(input))) {
            throw new BusinessException("IDEMPOTENCY_KEY_REUSE", "Idempotency-Key is already in use", HttpStatus.CONFLICT);
        }
        return switch (request.getStatus()) {
            case SUCCESS -> readStoredResult(request);
            case PROCESSING -> throw new BusinessException("REQUEST_PROCESSING", "request is processing", HttpStatus.CONFLICT);
            case BILLING_UNKNOWN -> throw billingUnknown();
            case FAILED -> throw new BusinessException("IDEMPOTENCY_KEY_REUSE",
                    "failed request requires a new Idempotency-Key", HttpStatus.CONFLICT);
        };
    }

    private Map<String, Object> readStoredResult(ModelRequest request) {
        try {
            return json.readValue(request.getResultReference(), new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored completion unavailable", e);
        }
    }

    private void validate(ChatCompletionRequest request, ApiKey key, String id) {
        if (id == null || id.isBlank() || id.length() > 64) {
            throw new BusinessException("INVALID_REQUEST", "Idempotency-Key is required", HttpStatus.BAD_REQUEST);
        }
        Integer maxTokens = request.maxTokens();
        if (maxTokens != null && (maxTokens < 1 || maxTokens > model.getMaxOutputTokens())) {
            throw new BusinessException("INVALID_REQUEST", "invalid max_tokens", HttpStatus.BAD_REQUEST);
        }
        if (!Arrays.asList(key.getAllowedModels().split(",")).contains(request.model())) {
            throw new BusinessException("MODEL_NOT_ALLOWED", "model is not allowed for this api key", HttpStatus.FORBIDDEN);
        }
        if (request.messages().stream().anyMatch(Objects::isNull)
                || request.tools() != null && request.tools().stream().anyMatch(Objects::isNull)) {
            throw new BusinessException("INVALID_REQUEST", "messages and tools must contain objects", HttpStatus.BAD_REQUEST);
        }
    }

    private int effectiveMaxTokens(ChatCompletionRequest request) {
        return request.maxTokens() == null ? model.getMaxOutputTokens() : request.maxTokens();
    }

    private long estimate(ChatCompletionRequest request) {
        long chars = request.messages().stream().mapToLong(message ->
                String.valueOf(message.getOrDefault("content", "")).length()
                        + (long) Objects.toString(message.get("tool_calls"), "").length()).sum();
        if (request.tools() != null) chars += request.tools().toString().length();
        if (chars > model.getMaxInputCharacters()) {
            throw new BusinessException("INVALID_REQUEST", "input is too large", HttpStatus.BAD_REQUEST);
        }
        int output = effectiveMaxTokens(request);
        double input = 0.0;
        for (Map<String, Object> message : request.messages()) {
            input += estimateContent(message.get("content"));
            input += Objects.toString(message.get("tool_calls"), "").length() / 4.0;
        }
        if (request.tools() != null) input += request.tools().toString().length() / 4.0;
        return Math.max(1, (long) Math.ceil(input)) + output + billing.getSafetyMargin();
    }

    private static double estimateContent(Object content) {
        if (content instanceof String text) return estimateText(text);
        if (content instanceof List<?> blocks) {
            double tokens = 0.0;
            for (Object block : blocks) {
                if (block instanceof Map<?, ?> part && "text".equals(part.get("type"))
                        && part.get("text") instanceof String text) {
                    tokens += estimateText(text);
                } else {
                    tokens += String.valueOf(block).length() / 4.0;
                }
            }
            return tokens;
        }
        return Objects.toString(content, "").length() / 4.0;
    }

    private static double estimateText(String text) {
        var parts = TEXT_PARTS.matcher(text);
        int han = 0;
        int words = 0;
        int other = 0;
        while (parts.find()) {
            if (parts.group("han") != null) han++;
            else if (parts.group("word") != null) words++;
            else other++;
        }
        return han / 1.8 + words / 0.75 + other;
    }

    private static String bearer(String header) {
        if (header == null || !header.startsWith("Bearer ")) {
            throw new BusinessException("INVALID_API_KEY", "invalid api key", HttpStatus.UNAUTHORIZED);
        }
        return header.substring(7).trim();
    }
}
