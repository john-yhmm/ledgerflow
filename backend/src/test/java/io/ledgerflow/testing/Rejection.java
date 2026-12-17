package io.ledgerflow.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.postgresql.util.PSQLException;

/**
 * Why PostgreSQL refused something. Tests compare this and not just "an exception happened", because a typing error or a
 * missing privilege would also be an exception.
 */
public record Rejection(String sqlState, String constraint) {

    public static final String CHECK_VIOLATION = "23514";
    public static final String UNIQUE_VIOLATION = "23505";
    public static final String FOREIGN_KEY_VIOLATION = "23503";
    public static final String NOT_NULL_VIOLATION = "23502";
    public static final String RESTRICT_VIOLATION = "23001";
    public static final String INSUFFICIENT_PRIVILEGE = "42501";

    public static Rejection of(ThrowingCallable action) {
        var thrown = catchThrowable(action);
        assertThat(thrown).as("expected PostgreSQL to reject this").isNotNull();
        return from(thrown);
    }

    public static Rejection from(Throwable thrown) {
        for (var cause = thrown; cause != null; cause = cause.getCause()) {
            if (cause instanceof PSQLException postgres && postgres.getServerErrorMessage() != null) {
                return new Rejection(
                        postgres.getSQLState(), postgres.getServerErrorMessage().getConstraint());
            }
        }
        throw new AssertionError("Not rejected by PostgreSQL", thrown);
    }
}
