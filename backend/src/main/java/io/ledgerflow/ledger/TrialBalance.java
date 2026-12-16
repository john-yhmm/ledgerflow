package io.ledgerflow.ledger;

import java.util.List;

/** All amounts in satang. Always calculated from the journal, never stored. */
record TrialBalance(String currency, List<Account> accounts, long totalDebitMinor, long totalCreditMinor) {

    /** @param balanceMinor positive when the account has a balance on its normal side */
    record Account(String code, String name, AccountType type, long debitMinor, long creditMinor, long balanceMinor) {

        static Account of(String code, String name, AccountType type, long debit, long credit) {
            var balance = type.growsOnDebit() ? Math.subtractExact(debit, credit) : Math.subtractExact(credit, debit);
            return new Account(code, name, type, debit, credit, balance);
        }
    }

    enum AccountType {
        ASSET,
        LIABILITY,
        REVENUE,
        EXPENSE;

        boolean growsOnDebit() {
            return this == ASSET || this == EXPENSE;
        }
    }

    static TrialBalance of(List<Account> accounts) {
        return new TrialBalance(
                "THB",
                accounts,
                accounts.stream().mapToLong(Account::debitMinor).reduce(0, Math::addExact),
                accounts.stream().mapToLong(Account::creditMinor).reduce(0, Math::addExact));
    }
}
