package io.ledgerflow.shared;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReasonTextTest {

    private static final Pattern FORMAT = Pattern.compile(ReasonText.FORMAT);

    @ParameterizedTest
    @ValueSource(
            strings = {
                "payment was registered late",
                "x",
                "ลูกค้าใช้คูปอง",
                "10 % voucher, see ticket #42",
                "émigré fee",
            })
    void a_reason_that_a_person_can_read_is_accepted(String reason) {
        assertThat(FORMAT.matcher(reason).matches()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " ",
                "...",
                " ",
                "​",
                "ok​",
                "ok‮koob",
                "two\nlines",
                "two lines",
                "two\u0085lines",
                "nul\u0000",
            })
    void a_reason_that_looks_empty_or_shows_other_text_is_refused(String reason) {
        assertThat(FORMAT.matcher(reason).matches()).isFalse();
    }

    @Test
    void a_reason_has_at_most_500_characters() {
        assertThat(FORMAT.matcher("a".repeat(500)).matches()).isTrue();
        assertThat(FORMAT.matcher("a".repeat(501)).matches()).isFalse();
    }
}
