package com.qai.contracts;

import static org.assertj.core.api.Assertions.assertThat;

import com.qai.generation.GenerationRuntimeService.BatchResult;
import com.qai.generation.GenerationRuntimeService.Outcome;
import com.qai.generation.GenerationService.Policy;
import com.qai.generation.GenerationService.ResultView;
import com.qai.generation.GenerationService.Run;
import com.qai.generation.GenerationService.Totals;
import com.qai.generation.RequirementService.RequirementView;
import com.qai.generation.RequirementService.SourceView;
import com.qai.generation.RequirementService.UploadResult;
import com.qai.generation.TraceabilityService.Automation;
import com.qai.generation.TraceabilityService.CaseRef;
import com.qai.generation.TraceabilityService.Count;
import com.qai.generation.TraceabilityService.Coverage;
import com.qai.generation.TraceabilityService.Discovered;
import com.qai.generation.TraceabilityService.Gaps;
import com.qai.generation.TraceabilityService.Requirements;
import com.qai.generation.TraceabilityService.Row;
import com.qai.generation.TraceabilityService.Target;
import com.qai.testcases.TestCaseExchange.ImportPreview;
import com.qai.testcases.TestCaseExchange.ImportRow;
import com.qai.testcases.TestCaseModel.Content;
import com.qai.testcases.TestCaseModel.DataItem;
import com.qai.testcases.TestCaseModel.Expected;
import com.qai.testcases.TestCaseModel.Ref;
import com.qai.testcases.TestCaseModel.Step;
import com.qai.testcases.TestCaseRules;
import com.qai.testcases.TestCaseService.Comparison;
import com.qai.testcases.TestCaseService.FieldChange;
import com.qai.testcases.TestCaseService.TestCaseView;
import com.qai.testcases.TestCaseStore.SimilarCase;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Phase 6 Java views must satisfy test-case.schema.json and test-generation.schema.json. */
class GenerationContractConformanceTest {

    private static final UUID ID = UUID.fromString(
        "01936b1e-7a3c-7cc2-9b1e-0123456789ab"
    );
    private static final Instant NOW = Instant.parse(
        "2026-12-10T10:15:30.123456Z"
    );

    static Content content() {
        return TestCaseRules.normalize(
            new Content(
                "Sign in with valid credentials",
                "Happy path",
                "sign in",
                "FUNCTIONAL",
                "POSITIVE",
                "P1",
                "MAJOR",
                List.of("smoke"),
                List.of("A user account exists"),
                List.of(new DataItem("password", "the account password", true)),
                List.of(
                    new Step(1, "Open /login", null, null),
                    new Step(
                        2,
                        "Submit the form",
                        "The dashboard opens",
                        "OBSERVED"
                    )
                ),
                List.of(
                    new Expected("The dashboard opens", "OBSERVED", null),
                    new Expected("A welcome toast", "INFERRED", null)
                ),
                List.of(new Ref("PAGE", ID, null)),
                "member",
                List.of("non-production"),
                "LOW",
                "AUTOMATABLE",
                "MEDIUM",
                List.of(),
                List.of("The toast is assumed")
            ),
            "UNKNOWN"
        );
    }

    private static void valid(String file, String def, Object value) {
        assertThat(
            ContractSchemas.validate(ContractSchemas.schema(file, def), value)
        )
            .as(def)
            .isEmpty();
    }

    @Test
    void testCaseViews() {
        Content c = content();
        valid("test-case.schema.json", "TestCaseContent", c);
        TestCaseView view = new TestCaseView(
            ID,
            ID,
            "TC-1",
            ID,
            "auth/login",
            "DRAFT",
            null,
            "GENERATED",
            1,
            TestCaseRules.fingerprint(c),
            TestCaseRules.contentHash(c, ID),
            TestCaseRules.basis(c),
            c,
            0,
            List.of(new SimilarCase(ID, "TC-2", "Sign in", 0.85)),
            NOW,
            NOW
        );
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("test-case.schema.json"),
                view
            )
        ).isEmpty();
        valid(
            "test-case.schema.json",
            "VersionComparison",
            new Comparison(
                ID,
                1,
                2,
                List.of(new FieldChange("priority", "P2", "P1"))
            )
        );
    }

    @Test
    void generationViews() {
        Totals totals = new Totals(1, 0, 2, 1, 1, 0);
        valid("test-generation.schema.json", "GenerationTotals", totals);
        valid(
            "test-generation.schema.json",
            "DraftBatchResult",
            new BatchResult(
                List.of(
                    new Outcome(0, "ACCEPTED", "CREATED", ID, ID, "TC-1", null)
                ),
                totals
            )
        );
        Map<String, Object> input = new LinkedHashMap<>();
        input.put(
            "sources",
            Map.of("exploration", true, "allRequirements", false)
        );
        input.put("useAi", false);
        valid(
            "test-generation.schema.json",
            "GenerationRun",
            new Run(ID, "RUNNING", input, totals, NOW, null, null)
        );
        valid(
            "test-generation.schema.json",
            "GenerationRun",
            new Run(ID, "SUCCEEDED", input, totals, NOW, NOW, "NO_PROVIDER")
        );
        valid(
            "test-generation.schema.json",
            "GenerationResult",
            new ResultView(
                ID,
                ID,
                "PROPOSED",
                "HIGH_RISK",
                "ui-functionality-design",
                ID,
                null,
                null,
                null,
                content(),
                null,
                NOW,
                null
            )
        );
        valid(
            "test-generation.schema.json",
            "GenerationPolicy",
            new Policy(true, true, true, false, 200, NOW)
        );
    }

    @Test
    void requirementAndTraceabilityViews() {
        SourceView source = new SourceView(
            ID,
            "USER_STORIES",
            "stories.md",
            "text/markdown",
            120,
            "a".repeat(64),
            2,
            NOW
        );
        valid(
            "test-generation.schema.json",
            "RequirementUploadResult",
            new UploadResult(source, 2, 0, List.of())
        );
        valid(
            "test-generation.schema.json",
            "Requirement",
            new RequirementView(
                ID,
                "REQ-1",
                "USER_STORY",
                "As a buyer…",
                null,
                "APPROVED",
                ID,
                null,
                null,
                null,
                1,
                NOW
            )
        );
        Target target = new Target("PAGE", ID, "Inventory", "/inventory");
        valid(
            "test-generation.schema.json",
            "TraceabilityRow",
            new Row(target, List.of(new CaseRef(ID, "TC-1", "DRAFT")), 0)
        );
        Coverage coverage = new Coverage(
            new Discovered(
                new Count(1, 0),
                new Count(2, 1),
                new Count(5, 1),
                new Count(1, 0)
            ),
            new Requirements(3, 1, 1),
            new Automation(2, Map.of("DRAFT", 2L), 0),
            new Gaps(List.of(target), List.of(), List.of(), 1, 0),
            "statement",
            NOW
        );
        valid("test-generation.schema.json", "CoverageReport", coverage);
        valid(
            "test-generation.schema.json",
            "ImportPreview",
            new ImportPreview(
                "CSV",
                true,
                false,
                List.of(
                    new ImportRow(
                        2,
                        "UPDATE",
                        "TC-1",
                        "Sign in",
                        List.of(),
                        List.of(new FieldChange("title", "a", "b"))
                    )
                ),
                Map.of("UPDATE", 1)
            )
        );
    }
}
