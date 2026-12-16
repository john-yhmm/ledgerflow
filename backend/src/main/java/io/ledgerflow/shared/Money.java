package io.ledgerflow.shared;

import java.util.Currency;
import java.util.Objects;

/**
 * An amount above zero in the smallest unit of its currency; for THB that is satang. Direction is never a sign: the
 * journal has a debit and a credit side for that.
 */
public record Money(long minorUnits, Currency currency) {

    private static final Currency THB = Currency.getInstance("THB");

    public Money {
        Objects.requireNonNull(currency, "currency");
        if (minorUnits <= 0) {
            throw new IllegalArgumentException("An amount must be above zero, but was " + minorUnits);
        }
    }

    public static Money thb(long satang) {
        return new Money(satang, THB);
    }
}
