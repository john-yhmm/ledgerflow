package io.ledgerflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class OperatorPropertiesTest {

    @ParameterizedTest
    @ValueSource(ints = {24, 72})
    void a_password_of_allowed_length_is_accepted(int length) {
        new ApplicationContextRunner()
                .withUserConfiguration(Properties.class)
                .withPropertyValues("ledgerflow.operator.password=" + "x".repeat(length))
                .run(context -> assertThat(context).hasNotFailed());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "seven77",
                "a-password-with-24-charsก",
                "12345678901234567890123456789012345678901234567890123456789012345678901234"
            })
    void a_wrong_password_stops_the_application_and_is_not_printed(String password, CapturedOutput output) {
        var application = new SpringApplicationBuilder(Properties.class)
                .web(WebApplicationType.NONE)
                .properties("spring.config.location=optional:classpath:/none/");

        assertThat(catchThrowable(() -> application.run("--ledgerflow.operator.password=" + password)))
                .isNotNull();

        assertThat(output).contains("ledgerflow.operator.password must have 24 to 72 printable ASCII characters");
        if (!password.isEmpty()) {
            assertThat(output).doesNotContain(password);
        }
    }

    @Test
    void the_password_is_not_part_of_the_text_form() {
        var password = "x".repeat(24);
        assertThat(new OperatorProperties(password)).asString().doesNotContain(password);
    }

    @EnableConfigurationProperties(OperatorProperties.class)
    static class Properties {}
}
