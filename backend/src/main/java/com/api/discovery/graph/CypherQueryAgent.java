package com.api.discovery.graph;

import com.api.discovery.dto.TokenUsage;
import com.api.discovery.service.ApiVectorIndexService;
import com.api.discovery.service.LlmCallResult;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class CypherQueryAgent {

    private static final int MAX_ATTEMPTS = 3;
    private static final Pattern NODE_LABEL_PATTERN = Pattern.compile(":(\\w+)");
    private static final Pattern WRITE_OPERATION_PATTERN =
            Pattern.compile("\\b(CREATE|MERGE|DELETE|DETACH|SET|REMOVE|DROP|CALL\\s+\\{)\\b", Pattern.CASE_INSENSITIVE);

    private final ChatClient chatClient;
    private final Neo4jClient neo4jClient;
    private final GraphSchemaService graphSchemaService;

    public AgentResult query(String naturalLanguageQuery) {
        GraphSchema schema = graphSchemaService.discoverSchema();
        String lastCypher = null;
        String lastError = null;
        TokenUsage tokenUsage = TokenUsage.zero();

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                LlmCallResult cypherGeneration = generateCypher(naturalLanguageQuery, schema, lastCypher, lastError, attempt);
                tokenUsage = tokenUsage.add(cypherGeneration.tokenUsage());
                lastCypher = cypherGeneration.content();
                lastCypher = sanitizeCypher(lastCypher);
                lastCypher = alignLabelsToSchema(lastCypher, schema);

                validateReadOnly(lastCypher);

                log.info("Agent attempt {} executing Cypher:\n{}", attempt, lastCypher);
                List<Map<String, Object>> results = new ArrayList<>(neo4jClient.query(lastCypher)
                        .fetch()
                        .all());

                if (results.isEmpty() && attempt < MAX_ATTEMPTS) {
                    lastError = """
                            Query executed successfully but returned 0 rows.
                            Broaden the search:
                            - Match Endpoint nodes (not only ApiService).
                            - Split the question into keywords and use OR across e.summary, e.description, e.path, e.operationId.
                            - Do NOT require the full phrase; e.g. 'list pets' should match summary 'Finds Pets by status' via keyword 'pet'.
                            - Treat list/find/get/search as similar read intents; prefer GET endpoints when the user asks to list or find.
                            - Use: WHERE toLower(e.summary) CONTAINS 'pet' OR toLower(e.path) CONTAINS 'pet'
                            """;
                    log.warn("Agent attempt {} returned 0 rows, retrying with broader strategy", attempt);
                    continue;
                }

                return new AgentResult(lastCypher, results, attempt, null, SearchStrategy.CYPHER, tokenUsage);
            } catch (Exception e) {
                lastError = e.getMessage();
                log.warn("Agent attempt {} failed: {}", attempt, lastError);
            }
        }

        return new AgentResult(lastCypher, List.of(), MAX_ATTEMPTS, lastError, SearchStrategy.CYPHER, tokenUsage);
    }

    /**
     * Hybrid path: vector cosine matches → expand to graph rows via Cypher, with LLM-generated Cypher fallback.
     */
    public AgentResult queryWithVectorContext(String naturalLanguageQuery, List<VectorSearchHit> vectorHits) {
        GraphSchema schema = graphSchemaService.discoverSchema();

        String expandCypher = buildVectorExpansionCypher(schema);
        List<Map<String, Object>> hitParams = vectorHits.stream()
                .map(this::toHitParam)
                .collect(Collectors.toList());

        log.info("Vector expansion Cypher:\n{}", expandCypher);
        List<Map<String, Object>> expanded = new ArrayList<>(neo4jClient.query(expandCypher)
                .bind(hitParams).to("hits")
                .fetch()
                .all());

        if (!expanded.isEmpty()) {
            return new AgentResult(expandCypher, expanded, 1, null, SearchStrategy.VECTOR_EXPAND, TokenUsage.zero());
        }

        String lastCypher = null;
        String lastError = "Vector expansion returned 0 rows";
        TokenUsage tokenUsage = TokenUsage.zero();
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                LlmCallResult cypherGeneration = generateCypherFromVectorHits(
                        naturalLanguageQuery, schema, vectorHits, lastCypher, lastError, attempt);
                tokenUsage = tokenUsage.add(cypherGeneration.tokenUsage());
                lastCypher = cypherGeneration.content();
                lastCypher = sanitizeCypher(lastCypher);
                lastCypher = alignLabelsToSchema(lastCypher, schema);
                validateReadOnly(lastCypher);

                log.info("Vector-guided Cypher attempt {}:\n{}", attempt, lastCypher);
                List<Map<String, Object>> results = new ArrayList<>(neo4jClient.query(lastCypher).fetch().all());
                if (!results.isEmpty()) {
                    return new AgentResult(lastCypher, results, attempt, null, SearchStrategy.VECTOR_CYPHER, tokenUsage);
                }
                lastError = "Vector-guided Cypher returned 0 rows";
            } catch (Exception e) {
                lastError = e.getMessage();
                log.warn("Vector-guided Cypher attempt {} failed: {}", attempt, lastError);
            }
        }

        return new AgentResult(lastCypher, List.of(), MAX_ATTEMPTS, lastError, SearchStrategy.VECTOR_CYPHER, tokenUsage);
    }

    private String buildVectorExpansionCypher(GraphSchema schema) {
        String serviceLabel = schema.labels().stream()
                .map(GraphSchema.LabelInfo::name)
                .filter(name -> name.toLowerCase().contains("service") || name.toLowerCase().contains("api"))
                .findFirst()
                .orElse("ApiService");
        String endpointLabel = schema.labels().stream()
                .map(GraphSchema.LabelInfo::name)
                .filter(name -> name.equalsIgnoreCase("endpoint"))
                .findFirst()
                .orElse("Endpoint");

        return """
                UNWIND $hits AS hit
                MATCH (s:`%s`)-[r]->(e:`%s`)
                WHERE type(r) CONTAINS 'ENDPOINT'
                  AND s.name = hit.apiName
                  AND (
                    hit.type = 'api'
                    OR (e.path = hit.path AND e.method = hit.method)
                  )
                RETURN DISTINCT s.name AS apiName,
                       s.version AS apiVersion,
                       e.method AS method,
                       e.path AS path,
                       e.summary AS summary,
                       e.description AS description,
                       hit.score AS similarityScore
                ORDER BY similarityScore DESC
                LIMIT 10
                """.formatted(serviceLabel, endpointLabel);
    }

    private Map<String, Object> toHitParam(VectorSearchHit hit) {
        Map<String, Object> param = new HashMap<>();
        param.put("type", hit.getType() != null ? hit.getType() : ApiVectorIndexService.TYPE_ENDPOINT);
        param.put("apiName", hit.getApiName());
        param.put("path", hit.getPath());
        param.put("method", hit.getMethod());
        param.put("score", hit.getSimilarityScore());
        return param;
    }

    private LlmCallResult generateCypherFromVectorHits(String userQuery,
                                                       GraphSchema schema,
                                                       List<VectorSearchHit> vectorHits,
                                                       String previousCypher,
                                                       String previousError,
                                                       int attempt) {
        String vectorContext = vectorHits.stream()
                .map(hit -> "- score=%.3f type=%s api=%s %s %s | %s".formatted(
                        hit.getSimilarityScore(),
                        hit.getType(),
                        hit.getApiName(),
                        hit.getMethod() != null ? hit.getMethod() : "",
                        hit.getPath() != null ? hit.getPath() : "",
                        hit.getText()))
                .collect(Collectors.joining("\n"));

        String systemPrompt = """
                You are a Neo4j Cypher agent. A vector search (cosine similarity) already found the most relevant API docs.
                Write a read-only Cypher query that returns graph details for those candidates.

                Use ONLY labels/relationships from the schema. Prefer filtering by apiName, path, and method from vector hits.
                Return: apiName, apiVersion, method, path, summary, description. LIMIT 10.

                Live graph schema:
                %s
                """.formatted(schema.toPromptDescription());

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("Question: ").append(userQuery).append("\n\n");
        userPrompt.append("Vector search candidates (cosine similarity):\n").append(vectorContext);

        if (attempt > 1) {
            userPrompt.append("\n\nPrevious Cypher failed:\n").append(previousCypher);
            userPrompt.append("\nError:\n").append(previousError);
        }

        return LlmCallResult.from(chatClient.prompt()
                .system(systemPrompt)
                .user(userPrompt.toString())
                .call()
                .chatResponse());
    }

    private LlmCallResult generateCypher(String userQuery,
                                         GraphSchema schema,
                                         String previousCypher,
                                         String previousError,
                                         int attempt) {
        String systemPrompt = """
                You are a Neo4j Cypher agent for an API knowledge graph.
                You must inspect the LIVE graph schema below and write an efficient read-only Cypher query.

                Agent workflow:
                1. Identify which labels and relationships in the schema answer the question.
                2. Use exact label names from the schema (case-sensitive).
                3. Search Endpoint summary/description/path/operationId — not ApiService metadata — for capability questions.
                4. For natural-language intent (e.g. "list pets"), extract keywords and match loosely:
                   - Split phrases into keywords; use OR across fields.
                   - "list" ≈ "find" ≈ "get" ≈ "search" for read operations.
                   - Match path segments (e.g. /pet) as strongly as summary text.
                5. Use sample endpoints below to see how data is actually worded.
                6. Return columns aliased as: apiName, apiVersion, method, path, summary, description.
                7. Always include LIMIT 10.

                Rules:
                - READ-ONLY: MATCH / OPTIONAL MATCH / WHERE / RETURN / WITH / ORDER BY only.
                - Never invent labels or properties not listed in the schema.
                - Avoid overly strict WHERE clauses that require the user's exact phrase.
                - Output ONLY the Cypher query, no markdown fences or explanation.

                Live graph schema:
                %s
                """.formatted(schema.toPromptDescription());

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("Question: ").append(userQuery);

        if (attempt > 1) {
            userPrompt.append("\n\nPrevious query failed.\n");
            userPrompt.append("Failed Cypher:\n").append(previousCypher).append('\n');
            userPrompt.append("Neo4j error:\n").append(previousError).append('\n');
            userPrompt.append("Fix the query using ONLY labels and relationships from the schema above.");
        }

        return LlmCallResult.from(chatClient.prompt()
                .system(systemPrompt)
                .user(userPrompt.toString())
                .call()
                .chatResponse());
    }

    String sanitizeCypher(String rawCypher) {
        String cypher = rawCypher == null ? "" : rawCypher.trim();
        cypher = cypher.replace("```cypher", "").replace("```", "").trim();

        if (!cypher.toUpperCase().contains("LIMIT")) {
            cypher = cypher + "\nLIMIT 10";
        }
        return cypher;
    }

    String alignLabelsToSchema(String cypher, GraphSchema schema) {
        Matcher matcher = NODE_LABEL_PATTERN.matcher(cypher);
        StringBuilder aligned = new StringBuilder();

        while (matcher.find()) {
            String usedLabel = matcher.group(1);
            Optional<String> resolved = schema.resolveLabel(usedLabel);
            if (resolved.isPresent() && !resolved.get().equals(usedLabel)) {
                matcher.appendReplacement(aligned, ":" + resolved.get());
            } else {
                matcher.appendReplacement(aligned, ":" + usedLabel);
            }
        }
        matcher.appendTail(aligned);
        return aligned.toString();
    }

    private void validateReadOnly(String cypher) {
        if (WRITE_OPERATION_PATTERN.matcher(cypher).find()) {
            throw new IllegalArgumentException("Generated query contains forbidden write operations");
        }
    }

    public enum SearchStrategy {
        CYPHER,
        VECTOR_EXPAND,
        VECTOR_CYPHER
    }

    public record AgentResult(
            String cypher,
            List<Map<String, Object>> results,
            int attempts,
            String error,
            SearchStrategy strategy,
            TokenUsage tokenUsage
    ) {
        public AgentResult(String cypher,
                           List<Map<String, Object>> results,
                           int attempts,
                           String error,
                           SearchStrategy strategy) {
            this(cypher, results, attempts, error, strategy, TokenUsage.zero());
        }

        public boolean isSuccess() {
            return error == null;
        }
    }
}