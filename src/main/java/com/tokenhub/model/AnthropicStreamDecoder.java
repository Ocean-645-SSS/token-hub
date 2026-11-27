package com.tokenhub.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tokenhub.model.ModelProvider.StreamInterruptedException;
import com.tokenhub.model.ModelProvider.StreamSink;
import com.tokenhub.model.ModelProvider.StreamUsage;
import com.tokenhub.model.ModelProvider.StreamWriteException;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class AnthropicStreamDecoder {
    private final ObjectMapper json;
    private final StreamSink sink;
    private final long created = Instant.now().getEpochSecond();
    private final Map<Integer, Integer> toolIndexes = new HashMap<>();
    private String id;
    private String model;
    private String finishReason;
    private Long inputTokens;
    private Long outputTokens;

    AnthropicStreamDecoder(ObjectMapper json, StreamSink sink) {
        this.json = json;
        this.sink = sink;
    }

    StreamUsage read(InputStream input) {
        ProviderSseReader reader = new ProviderSseReader(input);
        try {
            for (String data; (data = reader.nextData(sink)) != null;) {
                JsonNode event = json.readTree(data);
                switch (event.path("type").asText()) {
                    case "message_start" -> start(event.path("message"));
                    case "content_block_start" -> startBlock(event);
                    case "content_block_delta" -> delta(event);
                    case "message_delta" -> finish(event);
                    case "message_stop" -> {
                        if (id == null || finishReason == null) throw new StreamInterruptedException(null, null);
                        Long total = inputTokens != null && outputTokens != null
                                ? Math.addExact(inputTokens, outputTokens) : null;
                        StreamUsage usage = new StreamUsage(inputTokens, outputTokens, total);
                        if (total != null) sink.finalUsage(usage);
                        try {
                            emit(Map.of(), finishReason);
                        } catch (StreamWriteException e) {
                            throw new StreamWriteException((IOException) e.getCause(), usage);
                        }
                        return usage;
                    }
                    case "error" -> throw new StreamInterruptedException(null, null);
                    default -> { }
                }
            }
        } catch (IOException | ArithmeticException e) {
            throw new StreamInterruptedException(null, e);
        }
        throw new StreamInterruptedException(null, null);
    }

    private void start(JsonNode message) {
        id = requiredText(message.path("id"));
        model = requiredText(message.path("model"));
        inputTokens = tokenCount(message.path("usage").path("input_tokens"));
        emit(Map.of("role", "assistant"), null);
    }

    private void startBlock(JsonNode event) {
        JsonNode block = event.path("content_block");
        String type = block.path("type").asText();
        if ("text".equals(type)) {
            String text = block.path("text").asText("");
            if (!text.isEmpty()) emit(Map.of("content", text), null);
        } else if ("tool_use".equals(type)) {
            int streamIndex = index(event);
            int toolIndex = toolIndexes.size();
            if (toolIndexes.putIfAbsent(streamIndex, toolIndex) != null) {
                throw new StreamInterruptedException(null, null);
            }
            emitTool(Map.of("index", toolIndex, "id", requiredText(block.path("id")),
                    "type", "function", "function", Map.of("name", requiredText(block.path("name")), "arguments", "")));
        }
    }

    private void delta(JsonNode event) {
        JsonNode delta = event.path("delta");
        switch (delta.path("type").asText()) {
            case "text_delta" -> emit(Map.of("content", requiredText(delta.path("text"))), null);
            case "input_json_delta" -> {
                Integer toolIndex = toolIndexes.get(index(event));
                if (toolIndex != null) emitTool(Map.of("index", toolIndex,
                        "function", Map.of("arguments", requiredText(delta.path("partial_json")))));
            }
            default -> { }
        }
    }

    private void finish(JsonNode event) {
        String reason = event.path("delta").path("stop_reason").asText("");
        if (!reason.isEmpty()) finishReason = switch (reason) {
            case "tool_use" -> "tool_calls";
            case "max_tokens" -> "length";
            case "refusal" -> "content_filter";
            default -> "stop";
        };
        Long count = tokenCount(event.path("usage").path("output_tokens"));
        if (count != null) outputTokens = count;
    }

    private void emitTool(Map<String, Object> tool) {
        emit(Map.of("tool_calls", List.of(tool)), null);
    }

    private void emit(Map<String, Object> delta, String reason) {
        if (id == null) throw new StreamInterruptedException(null, null);
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", reason);
        try {
            sink.chunk(Map.of("id", id, "object", "chat.completion.chunk", "created", created,
                    "model", model, "choices", List.of(choice)));
        } catch (IOException e) {
            throw new StreamWriteException(e);
        }
    }

    private static Long tokenCount(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0
                ? value.longValue() : null;
    }

    private static int index(JsonNode event) {
        JsonNode index = event.path("index");
        if (!index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() < 0) {
            throw new StreamInterruptedException(null, null);
        }
        return index.intValue();
    }

    private static String requiredText(JsonNode node) {
        if (!node.isTextual()) throw new StreamInterruptedException(null, null);
        return node.textValue();
    }
}
