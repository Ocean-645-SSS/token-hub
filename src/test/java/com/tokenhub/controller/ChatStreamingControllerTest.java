package com.tokenhub.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tokenhub.common.BusinessException;
import com.tokenhub.model.ModelProvider;
import com.tokenhub.service.ChatCompletionService;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ChatStreamingControllerTest {
    private final ChatCompletionService service = mock(ChatCompletionService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final org.springframework.test.web.servlet.MockMvc mvc =
            MockMvcBuilders.standaloneSetup(new ChatController(service, json)).build();

    @Test void ordinaryRequestReturnsJson() throws Exception {
        when(service.complete(any(), any(), any())).thenReturn(Map.of("id", "ordinary"));
        mvc.perform(post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"m\",\"messages\":[{\"role\":\"user\"}]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value("ordinary"));
    }

    @Test void successWritesRequestedUsageAndDone() throws Exception {
        when(service.stream(any(), any(), any(), any())).thenAnswer(call -> {
            call.<ModelProvider.StreamSink>getArgument(3).chunk(Map.of("id", "stream", "choices", java.util.List.of()));
            return new ModelProvider.StreamUsage(10L, 2L, 12L);
        });
        mvc.perform(post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"m\",\"messages\":[{\"role\":\"user\"}],\"stream\":true,\"stream_options\":{\"include_usage\":true}}"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(content().string(containsString("\"total_tokens\":12")))
                .andExpect(content().string(containsString("data: [DONE]")));
    }

    @Test void billingFailureAfterFirstChunkOmitsDone() throws Exception {
        when(service.stream(any(), any(), any(), any())).thenAnswer(call -> {
            call.<ModelProvider.StreamSink>getArgument(3).chunk(Map.of("id", "stream"));
            throw new BusinessException("BILLING_UNKNOWN", "usage missing", HttpStatus.BAD_GATEWAY);
        });
        mvc.perform(post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"m\",\"messages\":[{\"role\":\"user\"}],\"stream\":true}"))
                .andExpect(content().string(containsString("BILLING_UNKNOWN")))
                .andExpect(content().string(not(containsString("[DONE]"))));
    }
}
