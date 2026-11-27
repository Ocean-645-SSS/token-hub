package com.tokenhub.model;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tokenhub.dto.ChatCompletionRequest;
import org.springframework.http.HttpHeaders;

import java.io.IOException;
import java.io.InputStream;
import java.util.*;

/** One OpenAI-compatible upstream endpoint (OpenAI, DeepSeek, vLLM, ...). */
public class OpenAiCompatibleModelProvider extends HttpModelProvider {

    public OpenAiCompatibleModelProvider(String code, String baseUrl, String apiKey,
                                         int connectTimeoutMs, int readTimeoutMs, ObjectMapper json) {
        super(code, baseUrl, apiKey, connectTimeoutMs, readTimeoutMs, json);
    }

    @Override protected String path() { return "/v1/chat/completions"; }

    @Override protected void applyHeaders(HttpHeaders headers) {
        if (!apiKey().isBlank()) headers.setBearerAuth(apiKey());
    }

    @Override protected Map<String, Object> buildBody(ChatCompletionRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", request.model());
        payload.put("messages", request.messages());
        payload.put("max_tokens", request.maxTokens());
        if (request.model().equals("deepseek-flash") || request.model().equals("deepseek-v4-pro")) {
            payload.put("thinking", Map.of("type", "disabled"));
        }
        if (request.tools() != null) payload.put("tools", request.tools());
        return payload;
    }

    @Override
    protected void addStreamOptions(Map<String, Object> payload) {
        payload.put("stream_options", Map.of("include_usage", true));
    }

    @Override
    protected StreamUsage parseStream(InputStream input, StreamSink sink) {
        ProviderSseReader reader = new ProviderSseReader(input);
        StreamUsage usage = null;
        try {
            for (String data; (data = reader.nextData(sink)) != null;) {
                if ("[DONE]".equals(data)) return usage;
                Map<String, Object> chunk = json().readValue(data, new TypeReference<>() {});
                if (chunk.containsKey("error") || !(chunk.get("choices") instanceof List<?> choices)) {
                    throw new StreamInterruptedException(usage, null);
                }
                if (choices.isEmpty()) {
                    if (usage == null && chunk.get("usage") instanceof Map<?, ?> stats) {
                        Long prompt = streamTokenCount(stats.get("prompt_tokens"));
                        Long completion = streamTokenCount(stats.get("completion_tokens"));
                        Long total = streamTokenCount(stats.get("total_tokens"));
                        if (prompt != null && completion != null && total != null
                                && total >= prompt && total - prompt == completion) {
                            usage = new StreamUsage(prompt, completion, total);
                            sink.finalUsage(usage);
                        }
                    }
                    continue;
                }
                chunk.remove("usage");
                try {
                    sink.chunk(chunk);
                } catch (IOException e) {
                    throw new StreamWriteException(e, usage);
                }
            }
        } catch (IOException e) {
            throw new StreamInterruptedException(usage, e);
        }
        throw new StreamInterruptedException(usage, null);
    }

    private static Long streamTokenCount(Object value) {
        if (value instanceof Integer count && count >= 0) return count.longValue();
        if (value instanceof Long count && count >= 0) return count;
        return null;
    }

    @Override protected ProviderResponse parse(String raw) throws Exception {
        Map<String, Object> result = json().readValue(raw, new TypeReference<>() { });
        Map<String, Object> usage = result.get("usage") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        return new ProviderResponse(result, number(usage.get("prompt_tokens")), number(usage.get("completion_tokens")), number(usage.get("total_tokens")));
    }

}
