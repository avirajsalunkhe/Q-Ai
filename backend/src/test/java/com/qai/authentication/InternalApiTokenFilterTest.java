package com.qai.authentication;

import static org.assertj.core.api.Assertions.assertThat;

import com.qai.contracts.ContractSchemas;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class InternalApiTokenFilterTest {

    private static final String TOKEN = "t".repeat(48);
    private final InternalApiTokenFilter filter = new InternalApiTokenFilter(
        new InternalApiProperties(TOKEN),
        ContractSchemas.MAPPER
    );

    private MockHttpServletResponse call(
        String path,
        String token
    ) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(
            "POST",
            path
        );
        request.setRequestURI(path);
        if (token != null) {
            request.addHeader(InternalApiTokenFilter.HEADER, token);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    @Test
    void rejectsMissingAndWrongTokensWithApiError() throws Exception {
        for (String token : new String[] {
            null,
            "",
            "wrong",
            TOKEN + "x",
            TOKEN.substring(1),
        }) {
            MockHttpServletResponse response = call("/internal/v1/jobs", token);
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getContentType()).isEqualTo(
                "application/problem+json"
            );
            var body = ContractSchemas.MAPPER.readTree(
                response.getContentAsString()
            );
            assertThat(body.get("code").asText()).isEqualTo("UNAUTHENTICATED");
            assertThat(
                ContractSchemas.schema("api-error.schema.json").validate(body)
            ).isEmpty();
        }
    }

    @Test
    void acceptsTheConfiguredToken() throws Exception {
        assertThat(call("/internal/v1/jobs", TOKEN).getStatus()).isEqualTo(200);
    }

    @Test
    void ignoresNonInternalPaths() throws Exception {
        assertThat(call("/api/v1/system/info", null).getStatus()).isEqualTo(
            200
        );
        assertThat(call("/internalx", null).getStatus()).isEqualTo(200);
    }

    @Test
    void neverPrintsTheTokenInToString() {
        assertThat(new InternalApiProperties(TOKEN).toString()).doesNotContain(
            TOKEN
        );
    }
}
