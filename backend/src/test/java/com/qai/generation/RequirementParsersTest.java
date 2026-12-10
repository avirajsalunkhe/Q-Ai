package com.qai.generation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.generation.RequirementParsers.Parsed;
import com.qai.generation.RequirementParsers.Result;
import org.junit.jupiter.api.Test;

class RequirementParsersTest {

    static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void markdownStoriesWithGherkinCriteria() {
        String md = """
        # Checkout

        - As a shopper I want to pay by card so that I can finish my order

        ## Acceptance criteria
        - Given a cart with items
          When I pay with a valid card
          Then the order confirmation is shown
        - Scenario: Declined card
          Given a declined card
          Then an error is shown
        """;
        Result r = RequirementParsers.parse("USER_STORIES", md, JSON);
        assertThat(r.items())
            .extracting(Parsed::kind)
            .containsExactly(
                "USER_STORY",
                "ACCEPTANCE_CRITERION",
                "ACCEPTANCE_CRITERION"
            );
        assertThat(r.items().get(1).parent()).isEqualTo(0);
        assertThat(r.items().get(1).body()).contains(
            "Then the order confirmation is shown"
        );
        assertThat(r.items().get(2).title()).isEqualTo("Declined card");
    }

    @Test
    void businessRulesAndEmptyText() {
        Result r = RequirementParsers.parse(
            "BUSINESS_RULES",
            "1. Orders over 500 need approval\n2. Refunds within 30 days",
            JSON
        );
        assertThat(r.items())
            .extracting(Parsed::kind)
            .containsOnly("BUSINESS_RULE")
            .hasSize(2);
        assertThat(
            RequirementParsers.parse("REQUIREMENTS", "\n\n", JSON).warnings()
        ).isNotEmpty();
    }

    @Test
    void csvNeedsTitleAndMapsKinds() {
        Result r = RequirementParsers.parse(
            "CSV",
            "id,title,kind,description,module\nR1,Login,user story,Sign in,auth\nR2,,,,\n",
            JSON
        );
        assertThat(r.items()).hasSize(1);
        assertThat(r.items().get(0).kind()).isEqualTo("USER_STORY");
        assertThat(r.items().get(0).externalRef()).isEqualTo("R1");
        assertThat(r.items().get(0).module()).isEqualTo("auth");
        assertThat(r.warnings()).hasSize(1);
        assertThatThrownBy(() ->
            RequirementParsers.parse("CSV", "name\nx\n", JSON)
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void openApiYamlAndJson() {
        String yaml = """
        openapi: 3.0.3
        info: {title: Shop, version: '1'}
        paths:
          /orders/{id}:
            parameters:
              - {name: id, in: path, required: true}
            get:
              operationId: getOrder
              summary: Fetch an order
              responses:
                '200': {description: The order}
                '404': {description: Not found}
            delete:
              responses:
                '204': {description: Deleted}
        """;
        Result r = RequirementParsers.parse("OPENAPI", yaml, JSON);
        assertThat(r.items())
            .extracting(Parsed::title)
            .containsExactly("GET /orders/{id}", "DELETE /orders/{id}");
        assertThat(r.items().get(0).externalRef()).isEqualTo("getOrder");
        assertThat(r.items().get(0).body())
            .contains("id (path, required)")
            .contains("404 Not found");
        Result j = RequirementParsers.parse(
            "OPENAPI",
            "{\"swagger\":\"2.0\",\"paths\":{\"/a\":{\"post\":{\"responses\":{}}}}}",
            JSON
        );
        assertThat(j.items())
            .extracting(Parsed::kind)
            .containsExactly("API_OPERATION");
    }

    @Test
    void openApiRejectsNonSpecsAndYamlBombs() {
        assertThatThrownBy(() ->
            RequirementParsers.parse("OPENAPI", "just: text", JSON)
        ).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
            RequirementParsers.parse("OPENAPI", "{not json", JSON)
        ).isInstanceOf(IllegalArgumentException.class);
        StringBuilder bomb = new StringBuilder(
            "openapi: 3.0.0\na: &a [x,x,x,x,x,x,x,x,x]\n"
        );
        for (int i = 0; i < 30; i++) bomb.append("b")
            .append(i)
            .append(": [*a,*a,*a,*a,*a,*a,*a,*a,*a]\n");
        assertThatThrownBy(() ->
            RequirementParsers.parse("OPENAPI", bomb.toString(), JSON)
        ).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
            RequirementParsers.parse(
                "OPENAPI",
                "openapi: 3.0.0\nx: !!java.io.File /tmp",
                JSON
            )
        ).isInstanceOf(IllegalArgumentException.class);
    }
}
