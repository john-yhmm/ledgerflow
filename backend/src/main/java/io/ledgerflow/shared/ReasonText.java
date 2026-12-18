package io.ledgerflow.shared;

/**
 * What an operator may write as the reason for a change: one line that a person can read, as it is stored. The audit log
 * is the only record of why money moved, so a reason that looks empty, or shows other text than it contains, is refused.
 *
 * <p>Refused are control and format characters, which include zero-width spaces and the characters that reverse the
 * direction of text, line and paragraph separators, and text without a single letter or digit. The database checks only
 * that a reason is not blank.
 */
public final class ReasonText {

    public static final String FORMAT = "(?=[^\\p{L}\\p{N}]*[\\p{L}\\p{N}])[^\\p{C}\\p{Zl}\\p{Zp}]{1,500}";
    public static final String MESSAGE = "must be one line of at most 500 characters with at least one letter or digit";

    private ReasonText() {}
}
