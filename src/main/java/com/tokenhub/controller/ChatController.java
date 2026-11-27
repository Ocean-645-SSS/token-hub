package com.tokenhub.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tokenhub.common.BusinessException;
import com.tokenhub.dto.ChatCompletionRequest;
import com.tokenhub.model.ModelProvider;
import com.tokenhub.service.ChatCompletionService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/chat")
public class ChatController {
    private final ChatCompletionService service;
    private final ObjectMapper json;

    public ChatController(ChatCompletionService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @PostMapping("/completions")
    public Object complete(@RequestHeader(value = "Authorization", required = false) String authorization,
                           @RequestHeader(value = "Idempotency-Key", required = false) String id,
                           @Valid @RequestBody ChatCompletionRequest request,
                           HttpServletResponse response) throws IOException {
        if (!Boolean.TRUE.equals(request.stream())) return service.complete(authorization, id, request);

        var metadata = new java.util.HashMap<String, Object>();
        try {
            var usage = service.stream(authorization, id, request, chunk -> {
                for (String key : List.of("id", "model", "created", "object")) {
                    if (chunk.containsKey(key)) metadata.put(key, chunk.get(key));
                }
                writeEvent(response, json.writeValueAsString(chunk));
            });
            if (request.includeStreamUsage()) {
                metadata.put("choices", List.of());
                metadata.put("usage", Map.of("prompt_tokens", usage.promptTokens(),
                        "completion_tokens", usage.completionTokens(), "total_tokens", usage.totalTokens()));
                writeEvent(response, json.writeValueAsString(metadata));
            }
            writeEvent(response, "[DONE]");
        } catch (ModelProvider.StreamWriteException disconnected) {
            // The service records the outcome before the disconnected response is closed.
        } catch (RuntimeException failure) {
            if (!response.isCommitted()) {
                response.resetBuffer();
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                throw failure;
            }
            var details = failure instanceof BusinessException business ? errorBody(business)
                    : errorBody(new BusinessException("STREAM_FAILED", "stream failed", HttpStatus.BAD_GATEWAY));
            writeEvent(response, json.writeValueAsString(details));
        }
        return null;
    }

    private void writeEvent(HttpServletResponse response, String data) throws IOException {
        if (!response.isCommitted()) {
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader("Cache-Control", "no-cache");
            response.setHeader("X-Accel-Buffering", "no");
        }
        response.getOutputStream().write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<Map<String, Object>> error(BusinessException e) {
        return ResponseEntity.status(e.status()).body(errorBody(e));
    }

    private Map<String, Object> errorBody(BusinessException error) {
        return Map.of("error", Map.of("code", error.code(), "message", error.getMessage()));
    }
}
