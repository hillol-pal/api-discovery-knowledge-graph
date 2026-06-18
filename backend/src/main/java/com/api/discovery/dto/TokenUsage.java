package com.api.discovery.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.ai.chat.metadata.Usage;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TokenUsage {

    private long promptTokens;
    private long completionTokens;
    private long totalTokens;

    public static TokenUsage zero() {
        return new TokenUsage(0, 0, 0);
    }

    public static TokenUsage from(Usage usage) {
        if (usage == null) {
            return zero();
        }
        return TokenUsage.builder()
                .promptTokens(nullToZero(usage.getPromptTokens()))
                .completionTokens(nullToZero(usage.getCompletionTokens()))
                .totalTokens(nullToZero(usage.getTotalTokens()))
                .build();
    }

    public TokenUsage add(TokenUsage other) {
        if (other == null) {
            return this;
        }
        return TokenUsage.builder()
                .promptTokens(promptTokens + other.promptTokens)
                .completionTokens(completionTokens + other.completionTokens)
                .totalTokens(totalTokens + other.totalTokens)
                .build();
    }

    private static long nullToZero(Integer value) {
        return value == null ? 0L : value.longValue();
    }
}