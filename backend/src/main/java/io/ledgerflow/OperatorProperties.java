package io.ledgerflow;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Checked here and not with {@code @Size}, because Spring Boot prints the rejected value of a validated property at
 * start-up. BCrypt reads at most 72 bytes, so a longer password would be cut without warning.
 */
@ConfigurationProperties("ledgerflow.operator")
record OperatorProperties(String password) {

    OperatorProperties {
        if (password == null || !password.matches("[!-~]{24,72}")) {
            throw new IllegalArgumentException(
                    "ledgerflow.operator.password must have 24 to 72 printable ASCII characters");
        }
    }

    @Override
    public String toString() {
        return "OperatorProperties[password=***]";
    }
}
