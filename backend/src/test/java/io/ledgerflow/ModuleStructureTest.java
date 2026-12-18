package io.ledgerflow;

import static java.util.stream.Collectors.toMap;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.ApplicationModule;
import org.springframework.modulith.core.ApplicationModules;

class ModuleStructureTest {

    private final ApplicationModules modules = ApplicationModules.of(LedgerflowApplication.class);

    @Test
    void modules_respect_their_declared_dependencies() {
        modules.verify();
    }

    /** The check above compares the code with the declarations. This one keeps the declarations from being loosened. */
    @Test
    void the_declared_dependencies_are_the_agreed_ones() {
        assertThat(Stream.of("orders", "payments", "ledger", "messaging", "audit", "shared")
                        .collect(toMap(module -> module, ModuleStructureTest::declaredDependencies)))
                .isEqualTo(Map.of(
                        "orders", Set.of("payments", "audit", "shared"),
                        "payments", Set.of("ledger", "messaging", "audit", "shared"),
                        "ledger", Set.of("shared"),
                        "messaging", Set.of("audit", "shared"),
                        "audit", Set.of(),
                        "shared", Set.of()));
    }

    private static Set<String> declaredDependencies(String module) {
        try {
            var declaration =
                    Class.forName("io.ledgerflow." + module + ".package-info").getAnnotation(ApplicationModule.class);
            return Set.of(declaration.allowedDependencies());
        } catch (ClassNotFoundException e) {
            throw new AssertionError("Module " + module + " has no declaration", e);
        }
    }

    @Test
    void all_modules_are_detected() {
        assertThat(modules.stream().map(module -> module.getIdentifier().toString()))
                .containsExactlyInAnyOrder("orders", "payments", "ledger", "messaging", "audit", "shared");
    }
}
