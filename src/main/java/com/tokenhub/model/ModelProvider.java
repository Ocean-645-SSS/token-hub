package com.tokenhub.model;

import com.tokenhub.dto.ChatCompletionRequest;
import java.io.IOException;
import java.util.Map;

public interface ModelProvider {
    String code();

    ProviderResponse complete(ChatCompletionRequest request);

    default StreamUsage stream(ChatCompletionRequest request, StreamSink sink) {
        throw new ModelProviderException("provider does not support streaming", false, null);
    }

    record ProviderResponse(Map<String, Object> body, Long promptTokens, Long completionTokens, Long totalTokens) {}

    record StreamUsage(Long promptTokens, Long completionTokens, Long totalTokens) {}

    @FunctionalInterface
    interface StreamSink {
        void chunk(Map<String, Object> chunk) throws IOException;

        default void checkActive() throws IOException { }

        default void finalUsage(StreamUsage usage) { }
    }

    class StreamWriteException extends RuntimeException {
        private final StreamUsage usage;

        public StreamWriteException(IOException cause) {
            this(cause, null);
        }

        public StreamWriteException(IOException cause, StreamUsage usage) {
            super("downstream stream closed", cause);
            this.usage = usage;
        }

        public StreamUsage usage() { return usage; }
    }

    class StreamInterruptedException extends ModelProviderException {
        private final StreamUsage usage;

        public StreamInterruptedException(StreamUsage usage, Throwable cause) {
            super("provider stream interrupted", Kind.OUTCOME_UNKNOWN, cause);
            this.usage = usage;
        }

        public StreamUsage usage() { return usage; }
    }
}
