package com.api.discovery.service;

import com.api.discovery.dto.SemanticSearchRequest;
import com.api.discovery.dto.SemanticSearchResponse;
import com.api.discovery.dto.SemanticSearchResult;
import com.api.discovery.dto.TokenUsage;
import com.api.discovery.graph.CypherQueryAgent;
import com.api.discovery.graph.VectorSearchHit;
import com.api.discovery.repository.ApiServiceRepository;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class ApiDiscoveryService {

    private final ApiServiceRepository repository;
    private final ApiVectorIndexService vectorIndexService;
    private final ChatClient chatClient;
    private final CypherQueryAgent cypherQueryAgent;

    public SemanticSearchResponse search(SemanticSearchRequest request) {
        long start = System.currentTimeMillis();
        TokenUsage tokenUsage = TokenUsage.zero();

        CypherQueryAgent.AgentResult agentResult;
        try {
            agentResult = resolveQuery(request);
            tokenUsage = tokenUsage.add(agentResult.tokenUsage());
        } catch (Exception e) {
            log.error("Discovery query failed", e);
            return buildLlmErrorResponse(request.getQuery(), e, tokenUsage, start);
        }

        if (!agentResult.isSuccess()) {
            log.error("Query agent exhausted retries. Strategy={}, error={}",
                    agentResult.strategy(), agentResult.error());
            return buildErrorResponse(request.getQuery(), agentResult.error(), tokenUsage, start);
        }

        List<Map<String, Object>> graphResults = agentResult.results();
        if (graphResults.isEmpty()) {
            return buildNoResultsResponse(request.getQuery(), tokenUsage, start);
        }

        LlmCallResult answerResult;
        try {
            answerResult = generateNaturalLanguageFromGraphResults(
                    request.getQuery(), graphResults, agentResult);
            tokenUsage = tokenUsage.add(answerResult.tokenUsage());
        } catch (Exception e) {
            log.error("LLM answer generation failed", e);
            return buildLlmErrorResponse(request.getQuery(), e, tokenUsage, start);
        }

        List<SemanticSearchResult> results = mapGraphResultsToDto(graphResults);

        return SemanticSearchResponse.builder()
                .naturalLanguageAnswer(answerResult.content())
                .results(results)
                .totalResults(results.size())
                .processingTimeMs(System.currentTimeMillis() - start)
                .tokenUsage(tokenUsage)
                .build();
    }

    private CypherQueryAgent.AgentResult resolveQuery(SemanticSearchRequest request) {
        CypherQueryAgent.AgentResult cypherResult = cypherQueryAgent.query(request.getQuery());

        if (cypherResult.isSuccess() && !cypherResult.results().isEmpty()) {
            log.info("Resolved via direct Cypher ({} rows)", cypherResult.results().size());
            return cypherResult;
        }

        log.info("Cypher returned no rows — falling back to vector search (cosine similarity)");
        int topK = request.getTopK() != null ? request.getTopK() : 5;
        List<VectorSearchHit> vectorHits = vectorIndexService.searchSimilar(request.getQuery(), topK);

        if (vectorHits.isEmpty()) {
            log.warn("Vector search also returned no candidates");
            return cypherResult;
        }

        log.info("Vector search found {} candidates; expanding via Cypher", vectorHits.size());
        return cypherQueryAgent.queryWithVectorContext(request.getQuery(), vectorHits);
    }

    private LlmCallResult generateNaturalLanguageFromGraphResults(String userQuery,
                                                                  List<Map<String, Object>> results,
                                                                  CypherQueryAgent.AgentResult agentResult) {
        String context = results.stream()
                .map(Map::toString)
                .collect(Collectors.joining("\n"));

        String prompt = """
                You are a helpful API documentation assistant.
                Answer the user's question using ONLY the graph query results below.
                Be clear and concise. Mention API service names and endpoint paths when relevant.

                User Question: %s

                Search strategy: %s
                Executed Cypher:
                %s

                Graph Results:
                %s
                """.formatted(userQuery, agentResult.strategy(), agentResult.cypher(), context);

        return LlmCallResult.from(chatClient.prompt()
                .user(prompt)
                .call()
                .chatResponse());
    }

    private List<SemanticSearchResult> mapGraphResultsToDto(List<Map<String, Object>> results) {
        return results.stream()
                .map(row -> SemanticSearchResult.builder()
                        .apiName(stringValue(row.get("apiName")))
                        .apiVersion(stringValue(row.get("apiVersion")))
                        .method(stringValue(row.get("method")))
                        .path(stringValue(row.get("path")))
                        .summary(stringValue(row.get("summary")))
                        .description(stringValue(row.get("description")))
                        .similarityScore(row.get("similarityScore") instanceof Number number
                                ? number.doubleValue() : 0.0)
                        .build())
                .collect(Collectors.toList());
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private SemanticSearchResponse buildNoResultsResponse(String query, TokenUsage tokenUsage, long start) {
        return SemanticSearchResponse.builder()
                .naturalLanguageAnswer("No matching APIs found in the knowledge graph for: \"" + query + "\"")
                .results(List.of())
                .totalResults(0)
                .processingTimeMs(System.currentTimeMillis() - start)
                .tokenUsage(tokenUsage)
                .build();
    }

    private SemanticSearchResponse buildErrorResponse(String query, String error, TokenUsage tokenUsage, long start) {
        return SemanticSearchResponse.builder()
                .naturalLanguageAnswer("Sorry, I could not query the knowledge graph after multiple attempts. "
                        + "The graph schema may have changed or the question needs to be rephrased.")
                .results(List.of())
                .totalResults(0)
                .processingTimeMs(System.currentTimeMillis() - start)
                .tokenUsage(tokenUsage)
                .build();
    }

    private SemanticSearchResponse buildLlmErrorResponse(String query, Exception e, TokenUsage tokenUsage, long start) {
        String message = resolveLlmErrorMessage(e);
        return SemanticSearchResponse.builder()
                .naturalLanguageAnswer(message)
                .results(List.of())
                .totalResults(0)
                .processingTimeMs(System.currentTimeMillis() - start)
                .tokenUsage(tokenUsage)
                .build();
    }

    private String resolveLlmErrorMessage(Exception e) {
        Throwable cause = e;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }

        String causeMessage = cause.getMessage() != null ? cause.getMessage().toLowerCase() : "";

        if (causeMessage.contains("server authentication")
                || causeMessage.contains("401")
                || causeMessage.contains("api key")) {
            return "OpenAI authentication failed. Set a valid OPENAI_API_KEY environment variable "
                    + "and restart the backend before using semantic search.";
        }

        return "Sorry, the AI service is unavailable right now. Please try again later.";
    }

    public List<Map<String, Object>> getGraphData() {
        return repository.getGraphData();
    }
}