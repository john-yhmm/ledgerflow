package io.ledgerflow.orders;

/** Names and descriptions: one line that a person can read as it is stored, like an operator's reason. */
final class Text {

    static final String ONE_LINE = "(?=[^\\p{L}\\p{N}]*[\\p{L}\\p{N}])[^\\p{C}\\p{Zl}\\p{Zp}]{1,200}";
    static final String MESSAGE = "must be one line of at most 200 characters with at least one letter or digit";

    private Text() {}
}
