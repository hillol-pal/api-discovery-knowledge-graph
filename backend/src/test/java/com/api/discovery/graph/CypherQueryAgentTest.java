package com.api.discovery.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Set;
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
import org.springframework.data.neo4j.core.Neo4jClient;

@ExtendWith(MockitoExtension.class)
class CypherQueryAgentTest {

    private final GraphSchema schema = new GraphSchema(
            List.of(
                    new GraphSchema.LabelInfo("ApiService", Set.of("name", "title", "version"), 2),
                    new GraphSchema.LabelInfo("Endpoint", Set.of("path", "method", "summary"), 30)
            ),
            List.of(new GraphSchema.RelationshipPattern("ApiService", "HAS_ENDPOINT", "Endpoint", 30)),
            List.of(new GraphSchema.ApiCatalogEntry("petstore", "Swagger Petstore", "1.0.7", 19)),
            List.of(new GraphSchema.EndpointSample("Petstore", "GET", "/pet/findByStatus", "Finds Pets by status."))
    );
    @Mock
    private ChatClient chatClient;
    @Mock
    private Neo4jClient neo4jClient;
    @Mock
    private GraphSchemaService graphSchemaService;
    @Mock
    private ChatClient.ChatClientRequestSpec requestSpec;
    @Mock
    private ChatClient.CallResponseSpec callResponseSpec;
    @Mock
    private Neo4jClient.UnboundRunnableSpec runnableSpec;
    @Mock
    private Neo4jClient.RecordFetchSpec<Map<String, Object>> recordFetchSpec;
    @Mock
    @SuppressWarnings("rawtypes")
    private Neo4jClient.OngoingBindSpec ongoingBindSpec;
    private CypherQueryAgent agent;

    @BeforeEach
    void setUp() {
        agent = new CypherQueryAgent(chatClient, neo4jClient, graphSchemaService);
    }

    @Test
    void sanitizeCypher_stripsMarkdownAndAddsLimit() {
        String sanitized = agent.sanitizeCypher("""
                ```cypher
                MATCH (s:ApiService) RETURN s.name AS apiName
                ```
                """);

        assertThat(sanitized).doesNotContain("```");
        assertThat(sanitized.toUpperCase()).contains("LIMIT 10");
    }

    @Test
    void alignLabelsToSchema_fixesCaseMismatchesFromSchema() {
        String aligned = agent.alignLabelsToSchema(
                "MATCH (s:APIService)-[:HAS_ENDPOINT]->(e:Endpoint) RETURN s.name AS apiName",
                schema
        );

        assertThat(aligned).contains(":ApiService");
        assertThat(aligned).doesNotContain(":APIService");
    }

    @Test
    void query_retriesWithSchemaContext_whenFirstCypherFails() {
        stubChatResponses(
                "MATCH (s:APIService) RETURN s.name AS apiName",
                "MATCH (s:ApiService)-[:HAS_ENDPOINT]->(e:Endpoint) RETURN s.name AS apiName, e.path AS path LIMIT 10"
        );

        when(neo4jClient.query(anyString())).thenReturn(runnableSpec);
        when(runnableSpec.fetch())
                .thenThrow(new RuntimeException("Invalid label APIService"))
                .thenReturn(recordFetchSpec);
        when(recordFetchSpec.all()).thenReturn(List.of(Map.of("apiName", "petstore", "path", "/pet")));

        CypherQueryAgent.AgentResult result = agent.query("Find Petstore endpoints");

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.attempts()).isEqualTo(2);
        assertThat(result.strategy()).isEqualTo(CypherQueryAgent.SearchStrategy.CYPHER);
        assertThat(result.tokenUsage().getPromptTokens()).isEqualTo(200);
        assertThat(result.tokenUsage().getCompletionTokens()).isEqualTo(40);
        assertThat(result.tokenUsage().getTotalTokens()).isEqualTo(240);
    }

    @Test
    void query_retriesWhenFirstCypherReturnsZeroRows() {
        stubChatResponses(
                """
                        MATCH (s:ApiService)-[:HAS_ENDPOINT]->(e:Endpoint)
                        WHERE toLower(e.summary) CONTAINS 'list pets'
                        RETURN s.name AS apiName, e.method AS method, e.path AS path, e.summary AS summary
                        LIMIT 10
                        """,
                """
                        MATCH (s:ApiService)-[:HAS_ENDPOINT]->(e:Endpoint)
                        WHERE toLower(e.summary) CONTAINS 'pet' OR toLower(e.path) CONTAINS 'pet'
                        RETURN s.name AS apiName, e.method AS method, e.path AS path, e.summary AS summary
                        LIMIT 10
                        """
        );

        when(neo4jClient.query(anyString())).thenReturn(runnableSpec);
        when(runnableSpec.fetch()).thenReturn(recordFetchSpec);
        when(recordFetchSpec.all())
                .thenReturn(List.of())
                .thenReturn(List.of(Map.of(
                        "apiName", "Petstore",
                        "method", "GET",
                        "path", "/pet/findByStatus",
                        "summary", "Finds Pets by status."
                )));

        CypherQueryAgent.AgentResult result = agent.query("Find the API to list pets in the available API services");

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.attempts()).isEqualTo(2);
        assertThat(result.results()).hasSize(1);
    }

    @Test
    void queryWithVectorContext_expandsVectorHitsIntoGraphRows() {
        when(graphSchemaService.discoverSchema()).thenReturn(schema);
        when(neo4jClient.query(anyString())).thenReturn(runnableSpec);
        when(runnableSpec.bind(any())).thenReturn(ongoingBindSpec);
        when(ongoingBindSpec.to("hits")).thenReturn(runnableSpec);
        when(runnableSpec.fetch()).thenReturn(recordFetchSpec);
        when(recordFetchSpec.all()).thenReturn(List.of(Map.of(
                "apiName", "Petstore",
                "method", "GET",
                "path", "/pet/findByStatus",
                "summary", "Finds Pets by status.",
                "similarityScore", 0.91
        )));

        List<VectorSearchHit> hits = List.of(VectorSearchHit.builder()
                .type("endpoint")
                .apiName("Petstore")
                .method("GET")
                .path("/pet/findByStatus")
                .text("Method: GET Path: /pet/findByStatus Summary: Finds Pets by status.")
                .similarityScore(0.91)
                .build());

        CypherQueryAgent.AgentResult result = agent.queryWithVectorContext("list pets", hits);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.strategy()).isEqualTo(CypherQueryAgent.SearchStrategy.VECTOR_EXPAND);
        assertThat(result.results()).hasSize(1);
        assertThat(result.results().get(0).get("similarityScore")).isEqualTo(0.91);
    }

    @Test
    void query_rejectsWriteOperations() {
        when(graphSchemaService.discoverSchema()).thenReturn(schema);
        stubChatResponses("MATCH (n) DELETE n");

        CypherQueryAgent.AgentResult result = agent.query("Delete everything");

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.error()).contains("forbidden write operations");
    }

    private void stubChatResponses(String... responses) {
        when(graphSchemaService.discoverSchema()).thenReturn(schema);
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        ChatResponse first = chatResponseWithUsage(responses[0], 100, 20);
        if (responses.length > 1) {
            ChatResponse second = chatResponseWithUsage(responses[1], 100, 20);
            when(callResponseSpec.chatResponse()).thenReturn(first, second);
        } else {
            when(callResponseSpec.chatResponse()).thenReturn(first);
        }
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