package com.tokenhub.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tokenhub.model.ModelProvider.StreamInterruptedException;
import com.tokenhub.model.ModelProvider.StreamUsage;
import com.tokenhub.model.ModelProvider.StreamWriteException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProviderStreamingTest {
    private final ObjectMapper json = new ObjectMapper();
    private final OpenAiCompatibleModelProvider openAi =
            new OpenAiCompatibleModelProvider("openai", "http://localhost", "", 1000, 1000, json);
    private final AnthropicProvider anthropic =
            new AnthropicProvider("anthropic", "http://localhost", "", 1000, 1000, json);

    @Test
    void openAiEmitsMultilineSseAndSeparatesFinalUsage() {
        var chunks = new ArrayList<Map<String, Object>>();
        var usage = openAi.parseStream(stream("""
                : heartbeat

                data: {"choices":
                data: [{"index":0,"delta":{"content":"你好"}}],"usage":null}

                data: {"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":3,"total_tokens":10}}

                data: [DONE]

                """), chunks::add);
        assertEquals(new StreamUsage(7L, 3L, 10L), usage);
        assertEquals(1, chunks.size());
        assertTrue(chunks.get(0).toString().contains("你好"));
        assertFalse(chunks.get(0).containsKey("usage"));
    }

    @Test
    void openAiPreservesAuthoritativeUsageWhenEofPrecedesDone() {
        var checkpoints = new ArrayList<StreamUsage>();
        var sink = new ModelProvider.StreamSink() {
            @Override public void chunk(Map<String, Object> chunk) { fail("usage is not content"); }

            @Override public void finalUsage(StreamUsage usage) { checkpoints.add(usage); }
        };
        var error = assertThrows(StreamInterruptedException.class, () -> openAi.parseStream(stream("""
                data: {"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":3,"total_tokens":10}}

                """), sink));
        assertEquals(new StreamUsage(7L, 3L, 10L), error.usage());
        assertEquals(java.util.List.of(error.usage()), checkpoints);
    }

    @Test
    void heartbeatOnlyStreamStillChecksDeadline() {
        var sink = new ModelProvider.StreamSink() {
            private int checks;

            @Override public void chunk(Map<String, Object> chunk) { fail("heartbeat is not content"); }

            @Override public void checkActive() throws IOException {
                if (++checks == 3) throw new IOException("stream deadline exceeded");
            }
        };
        var failure = assertThrows(StreamInterruptedException.class,
                () -> openAi.parseStream(stream(": ping\n\n: ping\n\n"), sink));
        assertNull(failure.usage());
        assertEquals("stream deadline exceeded", failure.getCause().getMessage());
    }

    @Test
    void anthropicAdaptsToolIndexAndUsesLatestCumulativeUsage() {
        var chunks = new ArrayList<Map<String, Object>>();
        var usage = anthropic.parseStream(stream(anthropicStream()), chunks::add);
        assertEquals(new StreamUsage(5L, 8L, 13L), usage);
        var choice = json.valueToTree(chunks.get(1)).path("choices").get(0);
        assertEquals(0, choice.path("delta").path("tool_calls").get(0).path("index").asInt(-1));
        var args = json.valueToTree(chunks.get(2)).path("choices").get(0)
                .path("delta").path("tool_calls").get(0).path("function").path("arguments");
        assertEquals("{", args.asText());
        assertEquals("tool_calls", json.valueToTree(chunks.get(3)).path("choices").get(0).path("finish_reason").asText());
    }

    @Test
    void anthropicPreservesKnownUsageIfClientDisconnectsAtFinalChunk() {
        var error = assertThrows(StreamWriteException.class, () -> anthropic.parseStream(stream(anthropicStream()), chunk -> {
            if (json.valueToTree(chunk).path("choices").get(0).path("finish_reason").isTextual()) throw new IOException();
        }));
        assertEquals(new StreamUsage(5L, 8L, 13L), error.usage());
    }

    private static ByteArrayInputStream stream(String wire) {
        return new ByteArrayInputStream(wire.getBytes(StandardCharsets.UTF_8));
    }

    private static String anthropicStream() {
        return """
                event: message_start
                data: {"type":"message_start","message":{"id":"message","model":"claude","usage":{"input_tokens":5}}}

                event: content_block_start
                data: {"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"call","name":"get_data","input":{}}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{"}}

                event: message_delta
                data: {"type":"message_delta","delta":{},"usage":{"output_tokens":3}}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":8}}

                event: message_stop
                data: {"type":"message_stop"}

                """;
    }
}
