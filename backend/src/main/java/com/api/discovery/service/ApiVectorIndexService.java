package com.api.discovery.service;

import com.api.discovery.graph.VectorSearchHit;
import com.api.discovery.model.APIService;
import com.api.discovery.model.Endpoint;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

/**
 * Indexes API/endpoint descriptions into the Neo4j vector store (cosine similarity)
 * and performs semantic similarity search at query time.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ApiVectorIndexService {

    public static final String TYPE_API = "api";
    public static final String TYPE_ENDPOINT = "endpoint";
    static final String META_TYPE = "type";
    static final String META_API_NAME = "apiName";
    static final String META_API_VERSION = "apiVersion";
    static final String META_METHOD = "method";
    static final String META_PATH = "path";
    static final String META_SUMMARY = "summary";
    private final VectorStore vectorStore;
    private final EmbeddingService embeddingService;

    public void indexApiService(APIService apiService) {
        List<String> documentIds = collectDocumentIds(apiService);
        if (!documentIds.isEmpty()) {
            vectorStore.delete(documentIds);
        }

        List<Document> documents = new ArrayList<>();
        documents.add(buildApiDocument(apiService));
        apiService.getEndpoints().forEach(endpoint -> documents.add(buildEndpointDocument(apiService, endpoint)));

        vectorStore.add(documents);
        log.info("Indexed {} vector documents for API '{}' (cosine similarity via Neo4j vector store)",
                documents.size(), apiService.getName());
    }

    public List<VectorSearchHit> searchSimilar(String query, int topK) {
        SearchRequest searchRequest = SearchRequest.builder()
                .query(query)
                .topK(topK)
                .similarityThreshold(0.0)
                .build();

        return vectorStore.similaritySearch(searchRequest).stream()
                .map(this::toHit)
                .collect(Collectors.toList());
    }

    private List<String> collectDocumentIds(APIService apiService) {
        List<String> ids = new ArrayList<>();
        ids.add(apiDocumentId(apiService.getName(), apiService.getVersion()));
        apiService.getEndpoints().forEach(endpoint ->
                ids.add(endpointDocumentId(apiService.getName(), endpoint.getMethod(), endpoint.getPath())));
        return ids;
    }

    private Document buildApiDocument(APIService apiService) {
        String text = embeddingService.buildApiEmbeddingText(apiService);
        Map<String, Object> metadata = baseMetadata(apiService.getName(), apiService.getVersion());
        metadata.put(META_TYPE, TYPE_API);

        return new Document(
                apiDocumentId(apiService.getName(), apiService.getVersion()),
                text,
                metadata
        );
    }

    private Document buildEndpointDocument(APIService apiService, Endpoint endpoint) {
        String text = embeddingService.buildEndpointEmbeddingText(endpoint);
        Map<String, Object> metadata = baseMetadata(apiService.getName(), apiService.getVersion());
        metadata.put(META_TYPE, TYPE_ENDPOINT);
        metadata.put(META_METHOD, endpoint.getMethod());
        metadata.put(META_PATH, endpoint.getPath());
        metadata.put(META_SUMMARY, endpoint.getSummary());

        return new Document(
                endpointDocumentId(apiService.getName(), endpoint.getMethod(), endpoint.getPath()),
                text,
                metadata
        );
    }

    private Map<String, Object> baseMetadata(String apiName, String apiVersion) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(META_API_NAME, apiName);
        metadata.put(META_API_VERSION, apiVersion != null ? apiVersion : "");
        return metadata;
    }

    private VectorSearchHit toHit(Document document) {
        Map<String, Object> metadata = document.getMetadata();
        return VectorSearchHit.builder()
                .documentId(document.getId())
                .type(stringValue(metadata.get(META_TYPE)))
                .apiName(stringValue(metadata.get(META_API_NAME)))
                .apiVersion(stringValue(metadata.get(META_API_VERSION)))
                .method(stringValue(metadata.get(META_METHOD)))
                .path(stringValue(metadata.get(META_PATH)))
                .summary(stringValue(metadata.get(META_SUMMARY)))
                .text(document.getText())
                .similarityScore(document.getScore() != null ? document.getScore() : 0.0)
                .build();
    }

    private String apiDocumentId(String apiName, String version) {
        return "api-" + sanitize(apiName) + "-" + sanitize(version);
    }

    private String endpointDocumentId(String apiName, String method, String path) {
        return "endpoint-" + sanitize(apiName) + "-" + sanitize(method) + "-" + sanitize(path);
    }

    private String sanitize(String value) {
        if (value == null) {
            return "unknown";
        }
        return value.replaceAll("[^a-zA-Z0-9]+", "_");
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}