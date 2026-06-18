package com.api.discovery.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.api.discovery.dto.SemanticSearchRequest;
import com.api.discovery.dto.SemanticSearchResponse;
import com.api.discovery.dto.SemanticSearchResult;
import com.api.discovery.graph.CypherQueryAgent;
import com.api.discovery.graph.CypherQueryAgent.SearchStrategy;
import com.api.discovery.graph.VectorSearchHit;
import com.api.discovery.repository.ApiServiceRepository;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.web.client.RestClientException;

@ExtendWith(MockitoExtension.class)
class ApiDiscoveryServiceTest {

    @Mock
    private ApiServiceRepository repository;

    @Mock
    private ApiVectorIndexService vectorIndexService;

    @Mock
    private ChatClient chatClient;

    @Mock
    private CypherQueryAgent cypherQueryAgent;

    @Mock
    private ChatClient.ChatClientRequestSpec requestSpec;

    @Mock
    private ChatClient.CallResponseSpec callResponseSpec;

    private ApiDiscoveryService discoveryService;

    @BeforeEach
    void setUp() {
        discoveryService = new ApiDiscoveryService(repository, vectorIndexService, chatClient, cypherQueryAgent);
    }

    @Test
    void search_returnsStructuredResults_whenCypherAgentSucceeds() {
        String userQuery = "Which APIs support user creation?";
        List<Map<String, Object>> graphRows = List.of(
                Map.of(
                        "apiName", "user-service",
                        "apiVersion", "1.0.0",
                        "method", "POST",
                        "path", "/users",
                        "summary", "Create user",
                        "description", "Creates a new user account"
                )
        );

        when(cypherQueryAgent.query(userQuery))
                .thenReturn(agentResult("MATCH ...", graphRows, SearchStrategy.CYPHER));
        stubAnswerGeneration("The User API exposes a POST /users endpoint for creating users.");

        SemanticSearchRequest request = new SemanticSearchRequest();
        request.setQuery(userQuery);

        SemanticSearchResponse response = discoveryService.search(request);

        assertThat(response.getTotalResults()).isEqualTo(1);
        assertThat(response.getTokenUsage().getPromptTokens()).isEqualTo(150);
        assertThat(response.getTokenUsage().getCompletionTokens()).isEqualTo(35);
        assertThat(response.getTokenUsage().getTotalTokens()).isEqualTo(185);
        assertThat(response.getResults()).containsExactly(
                SemanticSearchResult.builder()
                        .apiName("user-service")
                        .apiVersion("1.0.0")
                        .method("POST")
                        .path("/users")
                        .summary("Create user")
                        .description("Creates a new user account")
                        .build()
        );
        verify(vectorIndexService, never()).searchSimilar(anyString(), anyInt());
    }

    @Test
    void search_returnsNoResults_whenCypherAndVectorBothReturnEmpty() {
        when(cypherQueryAgent.query(anyString()))
                .thenReturn(agentResult("MATCH (n) RETURN n LIMIT 10", List.of(), SearchStrategy.CYPHER));
        when(vectorIndexService.searchSimilar(anyString(), anyInt())).thenReturn(List.of());

        SemanticSearchRequest request = new SemanticSearchRequest();
        request.setQuery("Find payment webhooks");

        SemanticSearchResponse response = discoveryService.search(request);

        assertThat(response.getTotalResults()).isZero();
        assertThat(response.getNaturalLanguageAnswer())
                .contains("No matching APIs found")
                .contains("Find payment webhooks");
        assertThat(response.getTokenUsage()).isNotNull();
        verify(vectorIndexService).searchSimilar("Find payment webhooks", 5);
    }

    @Test
    void search_returnsErrorResponse_whenCypherAgentFailsAndVectorIsEmpty() {
        when(cypherQueryAgent.query(anyString()))
                .thenReturn(new CypherQueryAgent.AgentResult(
                        "MATCH (s:BadLabel) RETURN s",
                        List.of(),
                        3,
                        "Unknown label BadLabel",
                        SearchStrategy.CYPHER));
        when(vectorIndexService.searchSimilar(anyString(), anyInt())).thenReturn(List.of());

        SemanticSearchRequest request = new SemanticSearchRequest();
        request.setQuery("Broken graph query");

        SemanticSearchResponse response = discoveryService.search(request);

        assertThat(response.getTotalResults()).isZero();
        assertThat(response.getNaturalLanguageAnswer())
                .contains("could not query the knowledge graph after multiple attempts");
        assertThat(response.getTokenUsage()).isNotNull();
    }

    @Test
    void search_fallsBackToVectorSearch_whenCypherReturnsNoRows() {
        List<Map<String, Object>> vectorExpandedRows = List.of(
                Map.of(
                        "apiName", "Petstore",
                        "apiVersion", "1.0.7",
                        "method", "GET",
                        "path", "/pet/findByStatus",
                        "summary", "Finds Pets by status.",
                        "similarityScore", 0.89
                )
        );

        when(cypherQueryAgent.query(anyString()))
                .thenReturn(agentResult("MATCH ... WHERE summary CONTAINS 'list pets'", List.of(), SearchStrategy.CYPHER));
        when(vectorIndexService.searchSimilar(anyString(), anyInt()))
                .thenReturn(List.of(VectorSearchHit.builder()
                        .type("endpoint")
                        .apiName("Petstore")
                        .method("GET")
                        .path("/pet/findByStatus")
                        .summary("Finds Pets by status.")
                        .text("Method: GET Path: /pet/findByStatus Summary: Finds Pets by status.")
                        .similarityScore(0.89)
                        .build()));
        when(cypherQueryAgent.queryWithVectorContext(anyString(), anyList()))
                .thenReturn(agentResult("UNWIND $hits ...", vectorExpandedRows, SearchStrategy.VECTOR_EXPAND));
        stubAnswerGeneration("Petstore provides GET /pet/findByStatus to list pets by status.");

        SemanticSearchRequest request = new SemanticSearchRequest();
        request.setQuery("Find the API to list pets in the available API services");

        SemanticSearchResponse response = discoveryService.search(request);

        assertThat(response.getTotalResults()).isEqualTo(1);
        assertThat(response.getResults().get(0).getPath()).isEqualTo("/pet/findByStatus");
        assertThat(response.getResults().get(0).getSimilarityScore()).isEqualTo(0.89);
        verify(cypherQueryAgent).queryWithVectorContext(anyString(), anyList());
    }

    @Test
    void search_usesCustomTopK_forVectorFallback() {
        when(cypherQueryAgent.query(anyString()))
                .thenReturn(agentResult("MATCH (n) RETURN n", List.of(), SearchStrategy.CYPHER));
        when(vectorIndexService.searchSimilar(anyString(), anyInt())).thenReturn(List.of());

        SemanticSearchRequest request = new SemanticSearchRequest();
        request.setQuery("list pets");
        request.setTopK(10);

        discoveryService.search(request);

        verify(vectorIndexService).searchSimilar("list pets", 10);
    }

    @Test
    void search_returnsLlmAuthError_whenAnswerGenerationFails() {
        when(cypherQueryAgent.query(anyString()))
                .thenReturn(agentResult("MATCH (n) RETURN n", List.of(
                        Map.of("apiName", "petstore", "path", "/pet")), SearchStrategy.CYPHER));

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.chatResponse()).thenThrow(new RestClientException(
                "Error while extracting response",
                new java.net.HttpRetryException("cannot retry due to server authentication, in streaming mode", 401)
        ));

        SemanticSearchRequest request = new SemanticSearchRequest();
        request.setQuery("Find payment APIs");

        SemanticSearchResponse response = discoveryService.search(request);

        assertThat(response.getNaturalLanguageAnswer())
                .contains("OpenAI authentication failed")
                .contains("OPENAI_API_KEY");
        assertThat(response.getTokenUsage()).isNotNull();
    }

    @Test
    void getGraphData_delegatesToRepository() {
        List<Map<String, Object>> graphData = List.of(
                Map.of(
                        "sourceId", 1L,
                        "sourceName", "user-service",
                        "targetId", 42L,
                        "targetName", "/users",
                        "relationship", "HAS_ENDPOINT"
                )
        );

        when(repository.getGraphData()).thenReturn(graphData);

        assertThat(discoveryService.getGraphData()).isEqualTo(graphData);
        verify(repository).getGraphData();
    }

    private CypherQueryAgent.AgentResult agentResult(String cypher,
                                                      List<Map<String, Object>> rows,
                                                      SearchStrategy strategy) {
        return new CypherQueryAgent.AgentResult(cypher, rows, 1, null, strategy);
    }

    private void stubAnswerGeneration(String answer) {
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.chatResponse()).thenReturn(chatResponseWithUsage(answer, 150, 35));
    }

    private ChatResponse chatResponseWithUsage(String content, int promptTokens, int completionTokens) {
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .usage(new DefaultUsage(promptTokens, completionTokens))
                .build();
        Generation generation = new Generation(new AssistantMessage(content));
        return ChatResponse.builder()
                .generations(List.of(generation))
                .metadata(metadata)
                .build();
    }
}