package com.api.discovery.graph;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GraphSchemaTest {

    @Test
    void resolveLabel_matchesCaseInsensitive() {
        GraphSchema schema = new GraphSchema(
                List.of(new GraphSchema.LabelInfo("ApiService", Set.of("name"), 1)),
                List.of(),
                List.of(),
                List.of()
        );

        assertThat(schema.resolveLabel("APIService")).contains("ApiService");
        assertThat(schema.resolveLabel("ApiService")).contains("ApiService");
    }

    @Test
    void toPromptDescription_includesLabelsRelationshipsAndCatalog() {
        GraphSchema schema = new GraphSchema(
                List.of(new GraphSchema.LabelInfo("ApiService", Set.of("name", "title"), 1)),
                List.of(new GraphSchema.RelationshipPattern("ApiService", "HAS_ENDPOINT", "Endpoint", 5)),
                List.of(new GraphSchema.ApiCatalogEntry("petstore", "Petstore", "1.0.0", 5)),
                List.of(new GraphSchema.EndpointSample("Petstore", "GET", "/pet/findByStatus", "Finds Pets by status."))
        );

        String prompt = schema.toPromptDescription();

        assertThat(prompt).contains("ApiService");
        assertThat(prompt).contains("HAS_ENDPOINT");
        assertThat(prompt).contains("name='petstore'");
        assertThat(prompt).contains("/pet/findByStatus");
    }
}