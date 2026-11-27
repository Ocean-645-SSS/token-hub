package com.tokenhub.controller;

import com.tokenhub.common.ApiResponse;
import com.tokenhub.common.BusinessException;
import com.tokenhub.common.ModelRequestStatus;
import com.tokenhub.config.AdminProperties;
import com.tokenhub.mapper.ModelRequestMapper;
import com.tokenhub.mapper.UserMapper;
import com.tokenhub.security.CurrentUser;
import com.tokenhub.service.TokenReservationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/model-requests")
public class AdminModelBillingController {
    private final Set<Long> administrators;
    private final UserMapper users;
    private final ModelRequestMapper requests;
    private final TokenReservationService reservations;

    public AdminModelBillingController(AdminProperties admin, UserMapper users, ModelRequestMapper requests,
                                       TokenReservationService reservations) {
        this.administrators = admin.allowedUserIds();
        this.users = users;
        this.requests = requests;
        this.reservations = reservations;
    }

    @PostMapping("/{id}/reconcile-usage")
    public ApiResponse<Void> reconcile(@PathVariable String id, @Valid @RequestBody Usage usage) {
        Long userId = CurrentUser.get();
        var user = userId != null && administrators.contains(userId) ? users.findById(userId) : null;
        if (user == null || user.getStatus() != 1) {
            throw new BusinessException("FORBIDDEN", "administrator access required", HttpStatus.FORBIDDEN);
        }
        if (Long.MAX_VALUE - usage.promptTokens() < usage.completionTokens()) {
            throw new BusinessException("INVALID_USAGE", "token total out of range", HttpStatus.BAD_REQUEST);
        }

        var request = requests.findByRequestId(id);
        if (request == null || !request.isStreaming()) {
            throw new BusinessException("MODEL_REQUEST_NOT_FOUND", "stream request not found", HttpStatus.NOT_FOUND);
        }
        if (request.getStatus() != ModelRequestStatus.BILLING_UNKNOWN
                || !usage.providerResponseId().equals(request.getProviderResponseId())
                || !reservations.checkpointStreamUsage(id, usage.promptTokens(), usage.completionTokens())) {
            throw new BusinessException("USAGE_CONFLICT", "request or provider usage conflicts", HttpStatus.CONFLICT);
        }
        reservations.reconcileStreamUsage(id, usage.promptTokens(), usage.completionTokens());
        return ApiResponse.success(null);
    }

    public record Usage(@NotBlank String providerResponseId, @NotNull @PositiveOrZero Long promptTokens,
                        @NotNull @PositiveOrZero Long completionTokens) {}
}
