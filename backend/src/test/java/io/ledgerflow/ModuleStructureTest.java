package io.ledgerflow;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;

class ModuleStructureTest {

    private final ApplicationModules modules = ApplicationModules.of(LedgerflowApplication.class);

    @Test
    void modules_respect_their_declared_dependencies() {
        modules.verify();
    }

    @Test
    void all_modules_are_detected() {
        assertThat(modules.stream().map(module -> module.getIdentifier().toString()))
                .containsExactlyInAnyOrder("payments", "ledger", "messaging", "audit", "shared");
    }
}
