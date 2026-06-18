package com.api.discovery.service;

import com.api.discovery.dto.TokenUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;

public record LlmCallResult(String content, TokenUsage tokenUsage) {

    public static LlmCallResult from(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return new LlmCallResult("", TokenUsage.zero());
        }
        Usage usage = response.getMetadata() != null ? response.getMetadata().getUsage() : null;
        return new LlmCallResult(response.getResult().getOutput().getText(), TokenUsage.from(usage));
    }
}