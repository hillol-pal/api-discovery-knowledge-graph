package com.api.discovery.graph;

import java.util.List;
import java.util.Optional;
import java.util.Set;

public record GraphSchema(
        List<LabelInfo> labels,
        List<RelationshipPattern> relationships,
        List<ApiCatalogEntry> apiCatalog,
        List<EndpointSample> endpointSamples
) {
    public boolean hasLabel(String label) {
        return labels.stream().anyMatch(l -> l.name().equals(label));
    }

    public Optional<String> resolveLabel(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return Optional.empty();
        }
        return labels.stream()
                .map(LabelInfo::name)
                .filter(known -> known.equals(candidate))
                .findFirst()
                .or(() -> labels.stream()
                        .map(LabelInfo::name)
                        .filter(known -> known.equalsIgnoreCase(candidate))
                        .findFirst());
    }

    public String toPromptDescription() {
        StringBuilder sb = new StringBuilder();

        sb.append("## Node labels (case-sensitive — copy exactly)\n");
        for (LabelInfo label : labels) {
            sb.append("- ").append(label.name())
                    .append(" [count=").append(label.nodeCount()).append("]")
                    .append(" properties: ").append(label.properties())
                    .append('\n');
        }

        sb.append("\n## Relationship patterns\n");
        for (RelationshipPattern rel : relationships) {
            sb.append("- (").append(rel.fromLabel()).append(")-[:")
                    .append(rel.type()).append("]->(").append(rel.toLabel())
                    .append(") [count=").append(rel.count()).append("]\n");
        }

        if (!apiCatalog.isEmpty()) {
            sb.append("\n## Ingested API services in this graph\n");
            for (ApiCatalogEntry api : apiCatalog) {
                sb.append("- name='").append(api.name()).append("'")
                        .append(", title='").append(api.title()).append("'")
                        .append(", version='").append(api.version()).append("'")
                        .append(", endpoints=").append(api.endpointCount())
                        .append('\n');
            }
        }

        if (!endpointSamples.isEmpty()) {
            sb.append("\n## Sample endpoints (use these to calibrate keyword search)\n");
            for (EndpointSample sample : endpointSamples) {
                sb.append("- [").append(sample.apiName()).append("] ")
                        .append(sample.method()).append(' ').append(sample.path())
                        .append(" — ").append(sample.summary())
                        .append('\n');
            }
        }

        return sb.toString();
    }

    public record LabelInfo(String name, Set<String> properties, long nodeCount) {}

    public record RelationshipPattern(String fromLabel, String type, String toLabel, long count) {}

    public record ApiCatalogEntry(String name, String title, String version, long endpointCount) {}

    public record EndpointSample(String apiName, String method, String path, String summary) {}
}