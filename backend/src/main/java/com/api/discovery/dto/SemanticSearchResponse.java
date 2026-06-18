package com.api.discovery.dto;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SemanticSearchResponse {

  private String naturalLanguageAnswer; // LLM-generated human readable answer
  private List<SemanticSearchResult> results; // Structured results from graph
  private int totalResults;
  private long processingTimeMs;
  private TokenUsage tokenUsage;
}
