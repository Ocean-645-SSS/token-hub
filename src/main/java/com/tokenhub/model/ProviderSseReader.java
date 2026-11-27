package com.tokenhub.model;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

final class ProviderSseReader {
    private final BufferedReader reader;

    ProviderSseReader(InputStream input) {
        reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
    }

    String nextData(ModelProvider.StreamSink sink) throws IOException {
        StringBuilder data = new StringBuilder();
        boolean hasData = false;
        while (true) {
            sink.checkActive();
            String line = reader.readLine();
            if (line == null) return null;
            sink.checkActive();
            if (line.isEmpty()) {
                if (hasData) return data.toString();
            } else if (line.equals("data") || line.startsWith("data:")) {
                if (hasData) data.append('\n');
                int start = line.startsWith("data: ") ? 6 : Math.min(line.length(), 5);
                data.append(line.substring(start));
                hasData = true;
            }
        }
    }
}
