package com.qai.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Enforces the modular-monolith rules from docs/ARCHITECTURE.md: the 24 modules exist, there are no cycles, every
 * module only uses the modules it is allowed to, and private subpackages (domain, internal, web) stay private.
 */
class ModuleBoundariesTest {

    static final List<String> MODULES = List.of(
        "common",
        "configuration",
        "authentication",
        "authorization",
        "users",
        "projects",
        "environments",
        "credentials",
        "ai",
        "agents",
        "orchestration",
        "discovery",
        "testcases",
        "testrepository",
        "generation",
        "execution",
        "reporting",
        "artifacts",
        "events",
        "audit",
        "scheduling",
        "notifications",
        "analytics",
        "maintenance"
    );

    /** Allowed module dependencies (besides itself). Keep in sync with each package-info and ARCHITECTURE.md. */
    static final Map<String, Set<String>> ALLOWED = Map.ofEntries(
        Map.entry("common", Set.of()),
        Map.entry("configuration", Set.of("common")),
        Map.entry(
            "authentication",
            Set.of("common", "configuration", "users", "authorization", "audit")
        ),
        Map.entry("events", Set.of("common", "configuration")),
        Map.entry("audit", Set.of("common", "configuration")),
        Map.entry("artifacts", Set.of("common", "configuration")),
        Map.entry(
            "orchestration",
            Set.of("common", "configuration", "events", "audit")
        ),
        Map.entry(
            "users",
            Set.of("common", "configuration", "audit", "events")
        ),
        Map.entry(
            "authorization",
            Set.of("common", "configuration", "users", "audit")
        ),
        Map.entry(
            "projects",
            Set.of(
                "common",
                "configuration",
                "users",
                "authorization",
                "audit",
                "events"
            )
        ),
        Map.entry(
            "environments",
            Set.of("common", "configuration", "projects", "audit", "events")
        ),
        Map.entry(
            "credentials",
            Set.of(
                "common",
                "configuration",
                "projects",
                "environments",
                "audit", "orchestration"
            )
        ),
        Map.entry("ai", Set.of("common", "configuration", "events", "audit")),
        Map.entry(
            "agents",
            Set.of(
                "common",
                "configuration",
                "orchestration",
                "ai",
                "artifacts",
                "events",
                "audit"
            )
        ),
        Map.entry(
            "discovery",
            Set.of(
                "common",
                "configuration",
                "orchestration", "projects", "ai",
                "agents",
                "environments",
                "credentials",
                "artifacts",
                "events",
                "audit"
            )
        ),
        Map.entry(
            "testcases",
            Set.of("common", "configuration", "projects", "events", "audit")
        ),
        Map.entry(
            "testrepository",
            Set.of(
                "common",
                "configuration",
                "testcases",
                "artifacts",
                "events",
                "audit"
            )
        ),
        Map.entry(
            "generation",
            Set.of(
                "common",
                "configuration",
                "orchestration",
                "agents",
                "testcases",
                "testrepository",
                "artifacts",
                "events",
                "audit"
            )
        ),
        Map.entry(
            "execution",
            Set.of(
                "common",
                "configuration",
                "orchestration",
                "notifications",
                "testrepository",
                "environments",
                "credentials",
                "testcases",
                "projects",
                "artifacts",
                "events",
                "audit"
            )
        ),
        Map.entry(
            "reporting",
            Set.of(
                "common",
                "configuration",
                "execution",
                "artifacts",
                "events"
            )
        ),
        Map.entry(
            "scheduling",
            Set.of(
                "common",
                "configuration",
                "orchestration",
                "discovery",
                "execution",
                "events",
                "audit"
            )
        ),
        Map.entry(
            "notifications",
            Set.of(
                "common",
                "configuration",
                "users",
                "events",
                "audit",
                "credentials",
                "environments"
            )
        ),
        Map.entry("analytics", Set.of("common", "configuration", "events")),
        Map.entry(
            "maintenance",
            Set.of(
                "common",
                "configuration",
                "orchestration",
                "agents",
                "discovery",
                "testcases",
                "testrepository",
                "generation",
                "execution",
                "events",
                "audit"
            )
        )
    );

    static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.qai");
    }

    @Test
    void everyModuleHasAPackageInfo() {
        for (String module : MODULES) {
            String resource = "com/qai/" + module + "/package-info.class";
            assertThat(getClass().getClassLoader().getResource(resource))
                .as(
                    "module %s must declare its boundary in package-info.java",
                    module
                )
                .isNotNull();
        }
    }

    @Test
    void allowedDependencyTableCoversEveryModule() {
        assertThat(ALLOWED.keySet()).containsExactlyInAnyOrderElementsOf(
            MODULES
        );
        Set<String> referenced = ALLOWED.values()
            .stream()
            .flatMap(Set::stream)
            .collect(Collectors.toSet());
        assertThat(MODULES).containsAll(referenced);
    }

    @Test
    void modulesAreFreeOfCycles() {
        slices()
            .matching("com.qai.(*)..")
            .should()
            .beFreeOfCycles()
            .check(classes);
    }

    static List<String> modules() {
        return MODULES;
    }

    /** common is the shared kernel: its subpackages (web, error, ids) are its public API, so it is exempt. */
    static List<String> modulesWithPrivateSubpackages() {
        return MODULES.stream()
            .filter(m -> !m.equals("common"))
            .toList();
    }

    @ParameterizedTest(name = "{0} only depends on allowed modules")
    @MethodSource("modules")
    void moduleOnlyDependsOnAllowedModules(String module) {
        Set<String> allowed = ALLOWED.get(module);
        String[] forbidden = MODULES.stream()
            .filter(m -> !m.equals(module) && !allowed.contains(m))
            .map(m -> "com.qai." + m + "..")
            .toArray(String[]::new);
        noClasses()
            .that()
            .resideInAPackage("com.qai." + module + "..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(forbidden)
            .allowEmptyShould(true)
            .check(classes);
    }

    @ParameterizedTest(name = "{0} keeps domain/internal/web private")
    @MethodSource("modulesWithPrivateSubpackages")
    void privateSubpackagesAreNotUsedByOtherModules(String module) {
        noClasses()
            .that()
            .resideOutsideOfPackage("com.qai." + module + "..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                "com.qai." + module + ".domain..",
                "com.qai." + module + ".internal..",
                "com.qai." + module + ".web..",
                "com.qai." + module + ".storage.local.."
            )
            .allowEmptyShould(true)
            .check(classes);
    }

    @Test
    void controllersLiveInWebPackages() {
        noClasses()
            .that()
            .areAnnotatedWith(
                org.springframework.web.bind.annotation.RestController.class
            )
            .should()
            .resideOutsideOfPackage("..web..")
            .check(classes);
    }

    @Test
    void entitiesAndRepositoriesLiveInDomainPackages() {
        noClasses()
            .that()
            .areAnnotatedWith(jakarta.persistence.Entity.class)
            .should()
            .resideOutsideOfPackage("..domain..")
            .check(classes);
        noClasses()
            .that()
            .areAssignableTo(
                org.springframework.data.repository.Repository.class
            )
            .should()
            .resideOutsideOfPackage("..domain..")
            .check(classes);
    }
}
