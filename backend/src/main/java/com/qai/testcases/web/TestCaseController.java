package com.qai.testcases.web;

import com.qai.common.web.PageResponse;
import com.qai.testcases.TestCaseQueryService;
import com.qai.testcases.TestCaseQueryService.TestCaseSummary;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@Tag(name = "Test cases")
@SecurityRequirement(name = "bearer")
public class TestCaseController {

    private final TestCaseQueryService testCases;

    public TestCaseController(TestCaseQueryService testCases) {
        this.testCases = testCases;
    }

    @GetMapping("/api/v1/projects/{projectId}/test-cases")
    @Operation(summary = "Test cases, most recently updated first")
    public PageResponse<TestCaseSummary> list(
        @PathVariable UUID projectId,
        @RequestParam(required = false) UUID moduleId,
        @RequestParam(required = false) @Pattern(
            regexp = "DRAFT|ACTIVE|DEPRECATED|ARCHIVED"
        ) String status,
        @RequestParam(required = false) @Pattern(
            regexp = "P[0-3]"
        ) String priority,
        @RequestParam(required = false) @Pattern(
            regexp = "[A-Z_]{2,24}"
        ) String category,
        @RequestParam(required = false) @Size(max = 200) String q,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return testCases.list(
            projectId,
            new TestCaseQueryService.Filter(
                moduleId,
                status,
                priority,
                category,
                q == null || q.isBlank() ? null : q.trim()
            ),
            page,
            size
        );
    }
}
