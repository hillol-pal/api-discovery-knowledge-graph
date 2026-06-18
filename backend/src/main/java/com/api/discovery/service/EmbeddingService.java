package com.api.discovery.service;

import com.api.discovery.model.APIService;
import com.api.discovery.model.Endpoint;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
public class EmbeddingService {

    /**
     * Persists embedding text on the graph node (vectors are stored separately in VectorStore).
     */
    @Transactional
    public void generateEmbeddingForApi(APIService apiService) {
        String embeddingText = buildApiEmbeddingText(apiService);
        if (embeddingText.isBlank()) {
            log.warn("No content to embed for API: {}", apiService.getName());
            return;
        }
        apiService.setEmbeddingText(embeddingText);
    }

    @Transactional
    public void generateEmbeddingForEndpoint(Endpoint endpoint) {
        String embeddingText = buildEndpointEmbeddingText(endpoint);
        if (embeddingText.isBlank()) {
            return;
        }
        endpoint.setEmbeddingText(embeddingText);
        log.debug("Prepared embedding text for endpoint: {} {}", endpoint.getMethod(), endpoint.getPath());
    }

    public String buildApiEmbeddingText(APIService api) {
        return String.join(" | ",
                "API: " + api.getTitle(),
                "Name: " + api.getName(),
                "Version: " + api.getVersion(),
                "Description: " + (api.getDescription() != null ? api.getDescription() : "")
        ).trim();
    }

    public String buildEndpointEmbeddingText(Endpoint endpoint) {
        StringBuilder sb = new StringBuilder();

        sb.append("Method: ").append(endpoint.getMethod()).append(" ");
        sb.append("Path: ").append(endpoint.getPath()).append(" ");

        if (endpoint.getSummary() != null) {
            sb.append("Summary: ").append(endpoint.getSummary()).append(" ");
        }
        if (endpoint.getDescription() != null) {
            sb.append("Description: ").append(endpoint.getDescription()).append(" ");
        }
        if (endpoint.getOperationId() != null) {
            sb.append("OperationId: ").append(endpoint.getOperationId());
        }

        // Add parameter info
        if (!endpoint.getParameters().isEmpty()) {
            sb.append(" Parameters: ");
            String params = endpoint.getParameters().stream()
                    .map(p -> p.getName() + " (" + p.getIn() + ")")
                    .collect(Collectors.joining(", "));
            sb.append(params);
        }

        return sb.toString().trim();
    }

    public void generateEmbeddingsForApi(APIService apiService) {
        generateEmbeddingForApi(apiService);
        apiService.getEndpoints().forEach(this::generateEmbeddingForEndpoint);
    }
}
