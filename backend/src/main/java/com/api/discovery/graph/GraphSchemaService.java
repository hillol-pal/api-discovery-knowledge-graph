package com.api.discovery.graph;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class GraphSchemaService {

    private final Neo4jClient neo4jClient;

    public GraphSchema discoverSchema() {
        List<String> labelNames = fetchLabels();
        List<GraphSchema.LabelInfo> labels = labelNames.stream()
                .map(this::describeLabel)
                .sorted(Comparator.comparing(GraphSchema.LabelInfo::name))
                .toList();

        List<GraphSchema.RelationshipPattern> relationships = fetchRelationshipPatterns();
        List<GraphSchema.ApiCatalogEntry> apiCatalog = fetchApiCatalog(labels);
        List<GraphSchema.EndpointSample> endpointSamples = fetchEndpointSamples(labels);

        log.debug("Discovered graph schema: {} labels, {} relationship patterns, {} APIs, {} endpoint samples",
                labels.size(), relationships.size(), apiCatalog.size(), endpointSamples.size());

        return new GraphSchema(labels, relationships, apiCatalog, endpointSamples);
    }

    private List<String> fetchLabels() {
        return neo4jClient.query("CALL db.labels() YIELD label RETURN label ORDER BY label")
                .fetch()
                .all()
                .stream()
                .map(row -> (String) row.get("label"))
                .toList();
    }

    private GraphSchema.LabelInfo describeLabel(String label) {
        long count = countNodes(label);
        Set<String> properties = fetchPropertiesForLabel(label);
        return new GraphSchema.LabelInfo(label, properties, count);
    }

    private long countNodes(String label) {
        String cypher = "MATCH (n:`" + escapeLabel(label) + "`) RETURN count(n) AS count";
        return neo4jClient.query(cypher)
                .fetch()
                .one()
                .map(row -> ((Number) row.get("count")).longValue())
                .orElse(0L);
    }

    private Set<String> fetchPropertiesForLabel(String label) {
        String cypher = """
                MATCH (n:`%s`)
                WITH n LIMIT 25
                UNWIND keys(n) AS key
                RETURN collect(DISTINCT key) AS properties
                """.formatted(escapeLabel(label));

        return neo4jClient.query(cypher)
                .fetch()
                .one()
                .map(row -> {
                    Object raw = row.get("properties");
                    if (raw instanceof Collection<?> collection) {
                        TreeSet<String> sorted = new TreeSet<>();
                        collection.forEach(value -> sorted.add(String.valueOf(value)));
                        return sorted;
                    }
                    return Set.<String>of();
                })
                .orElseGet(LinkedHashSet::new);
    }

    private List<GraphSchema.RelationshipPattern> fetchRelationshipPatterns() {
        String cypher = """
                MATCH (a)-[r]->(b)
                RETURN labels(a)[0] AS fromLabel, type(r) AS relationship, labels(b)[0] AS toLabel, count(*) AS count
                ORDER BY count DESC
                """;

        return neo4jClient.query(cypher)
                .fetch()
                .all()
                .stream()
                .map(row -> new GraphSchema.RelationshipPattern(
                        (String) row.get("fromLabel"),
                        (String) row.get("relationship"),
                        (String) row.get("toLabel"),
                        ((Number) row.get("count")).longValue()
                ))
                .toList();
    }

    private List<GraphSchema.ApiCatalogEntry> fetchApiCatalog(List<GraphSchema.LabelInfo> labels) {
        String serviceLabel = labels.stream()
                .map(GraphSchema.LabelInfo::name)
                .filter(name -> name.toLowerCase().contains("service") || name.toLowerCase().contains("api"))
                .findFirst()
                .orElse(null);

        if (serviceLabel == null) {
            return List.of();
        }

        String endpointLabel = labels.stream()
                .map(GraphSchema.LabelInfo::name)
                .filter(name -> name.equalsIgnoreCase("endpoint"))
                .findFirst()
                .orElse("Endpoint");

        String cypher = """
                MATCH (s:`%s`)
                OPTIONAL MATCH (s)-[r]->(e:`%s`)
                WHERE type(r) CONTAINS 'ENDPOINT'
                RETURN s.name AS name, s.title AS title, s.version AS version, count(e) AS endpointCount
                ORDER BY s.name
                """.formatted(escapeLabel(serviceLabel), escapeLabel(endpointLabel));

        List<GraphSchema.ApiCatalogEntry> catalog = new ArrayList<>();
        for (Map<String, Object> row : neo4jClient.query(cypher).fetch().all()) {
            catalog.add(new GraphSchema.ApiCatalogEntry(
                    stringValue(row.get("name")),
                    stringValue(row.get("title")),
                    stringValue(row.get("version")),
                    row.get("endpointCount") instanceof Number number ? number.longValue() : 0L
            ));
        }
        return catalog;
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private List<GraphSchema.EndpointSample> fetchEndpointSamples(List<GraphSchema.LabelInfo> labels) {
        String serviceLabel = labels.stream()
                .map(GraphSchema.LabelInfo::name)
                .filter(name -> name.toLowerCase().contains("service") || name.toLowerCase().contains("api"))
                .findFirst()
                .orElse(null);

        String endpointLabel = labels.stream()
                .map(GraphSchema.LabelInfo::name)
                .filter(name -> name.equalsIgnoreCase("endpoint"))
                .findFirst()
                .orElse("Endpoint");

        if (serviceLabel == null) {
            return List.of();
        }

        String cypher = """
                MATCH (s:`%s`)-[r]->(e:`%s`)
                WHERE type(r) CONTAINS 'ENDPOINT'
                RETURN s.name AS apiName, e.method AS method, e.path AS path, e.summary AS summary
                ORDER BY s.name, e.path
                LIMIT 40
                """.formatted(escapeLabel(serviceLabel), escapeLabel(endpointLabel));

        List<GraphSchema.EndpointSample> samples = new ArrayList<>();
        for (Map<String, Object> row : neo4jClient.query(cypher).fetch().all()) {
            samples.add(new GraphSchema.EndpointSample(
                    stringValue(row.get("apiName")),
                    stringValue(row.get("method")),
                    stringValue(row.get("path")),
                    stringValue(row.get("summary"))
            ));
        }
        return samples;
    }

    private String escapeLabel(String label) {
        return label.replace("`", "``");
    }
}