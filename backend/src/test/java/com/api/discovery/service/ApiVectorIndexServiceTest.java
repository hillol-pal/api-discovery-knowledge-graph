package com.api.discovery.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.api.discovery.graph.VectorSearchHit;
import com.api.discovery.model.APIService;
import com.api.discovery.model.Endpoint;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

@ExtendWith(MockitoExtension.class)
class ApiVectorIndexServiceTest {

    @Mock
    private VectorStore vectorStore;

    private EmbeddingService embeddingService;
    private ApiVectorIndexService vectorIndexService;

    @BeforeEach
    void setUp() {
        embeddingService = new EmbeddingService();
        vectorIndexService = new ApiVectorIndexService(vectorStore, embeddingService);
    }

    @Test
    void indexApiService_deletesOldDocumentsAndAddsApiAndEndpointVectors() {
        APIService apiService = buildPetstoreApi();

        vectorIndexService.indexApiService(apiService);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> deleteCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).delete(deleteCaptor.capture());
        assertThat(deleteCaptor.getValue())
                .contains("api-Petstore-1_0_7")
                .contains("endpoint-Petstore-GET-_pet_findByStatus");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> addCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(addCaptor.capture());

        List<Document> documents = addCaptor.getValue();
        assertThat(documents).hasSize(2);
        assertThat(documents.get(0).getMetadata().get("type")).isEqualTo("api");
        assertThat(documents.get(1).getMetadata().get("type")).isEqualTo("endpoint");
        assertThat(documents.get(1).getText()).contains("/pet/findByStatus");
    }

    @Test
    void searchSimilar_returnsMappedHitsWithCosineScores() {
        Document doc = Document.builder()
                .id("endpoint-Petstore-GET-_pet_findByStatus")
                .text("Method: GET Path: /pet/findByStatus Summary: Finds Pets by status.")
                .metadata("type", "endpoint")
                .metadata("apiName", "Petstore")
                .metadata("apiVersion", "1.0.7")
                .metadata("method", "GET")
                .metadata("path", "/pet/findByStatus")
                .metadata("summary", "Finds Pets by status.")
                .score(0.87)
                .build();

        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(doc));

        List<VectorSearchHit> hits = vectorIndexService.searchSimilar("list pets", 5);

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).getApiName()).isEqualTo("Petstore");
        assertThat(hits.get(0).getPath()).isEqualTo("/pet/findByStatus");
        assertThat(hits.get(0).getSimilarityScore()).isEqualTo(0.87);
    }

    private APIService buildPetstoreApi() {
        APIService api = new APIService();
        api.setName("Petstore");
        api.setTitle("Swagger Petstore");
        api.setVersion("1.0.7");
        api.setDescription("A sample API that uses a petstore as an example");

        Endpoint endpoint = new Endpoint();
        endpoint.setMethod("GET");
        endpoint.setPath("/pet/findByStatus");
        endpoint.setSummary("Finds Pets by status.");
        api.getEndpoints().add(endpoint);

        return api;
    }
}