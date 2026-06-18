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
public class SemanticSearchResult {

    private String apiName;
    private String apiVersion;
    private String method;
    private String path;
    private String summary;
    private String description;
    private double similarityScore;
    private List<String> parameters;           // Simplified for response
}
