package io.ledgerflow;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.simpleNameEndingWith;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.TestDatabase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

/** Rules for the tests themselves. Breaking one of them makes other tests pass without testing anything. */
class TestRulesTest {

    private final JavaClasses tests = new ClassFileImporter()
            .withImportOption(new ImportOption.OnlyIncludeTests())
            .importPackages("io.ledgerflow");

    /** Also covers @DataJpaTest and @JdbcTest, which carry the annotation themselves. */
    @Test
    void no_test_is_rolled_back_at_the_end() {
        var reason = "a rollback hides everything PostgreSQL checks at commit, such as the balance of an entry";
        // Spring's test support accepts both annotations.
        for (var annotation : List.of(Transactional.class, jakarta.transaction.Transactional.class)) {
            noClasses().should().beMetaAnnotatedWith(annotation).because(reason).check(tests);
            noMethods().should().beMetaAnnotatedWith(annotation).because(reason).check(tests);
        }
    }

    @Test
    void tests_that_need_docker_are_named_IT() {
        noClasses()
                .that(simpleNameEndingWith("Test"))
                .and()
                .areNotAssignableFrom(DatabaseTest.class)
                .and()
                .doNotHaveSimpleName(TestRulesTest.class.getSimpleName())
                .should()
                .beAssignableTo(assignableTo(DatabaseTest.class))
                .orShould()
                .dependOnClassesThat()
                .areAssignableTo(TestDatabase.class)
                .because("verify.sh quick runs them without Docker")
                .check(tests);
    }
}
