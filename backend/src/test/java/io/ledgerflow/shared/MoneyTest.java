package io.ledgerflow.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.Currency;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MoneyTest {

    @Test
    void the_same_number_in_another_currency_is_different_money() {
        assertThat(Money.thb(100)).isEqualTo(Money.thb(100));
        assertThat(Money.thb(100)).isNotEqualTo(new Money(100, Currency.getInstance("USD")));
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, Long.MIN_VALUE})
    void an_amount_is_above_zero(long minorUnits) {
        assertThatIllegalArgumentException().isThrownBy(() -> Money.thb(minorUnits));
    }

    @Test
    void an_amount_has_a_currency() {
        assertThatNullPointerException().isThrownBy(() -> new Money(1, null));
    }
}
