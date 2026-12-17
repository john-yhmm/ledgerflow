package io.ledgerflow.ledger;

import java.math.BigInteger;
import java.util.List;

/**
 * All amounts in satang. Always calculated from the journal, never stored. The sum of many 64-bit amounts can be larger
 * than 64 bits, and one absurd amount reported by a provider must not take away the view of everything else.
 */
record TrialBalance(String currency, List<Account> accounts, BigInteger totalDebitMinor, BigInteger totalCreditMinor) {

    /** @param balanceMinor positive when the account has a balance on its normal side */
    record Account(
            String code,
            String name,
            AccountType type,
            BigInteger debitMinor,
            BigInteger creditMinor,
            BigInteger balanceMinor) {

        static Account of(String code, String name, AccountType type, BigInteger debit, BigInteger credit) {
            var balance = type.growsOnDebit() ? debit.subtract(credit) : credit.subtract(debit);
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
                accounts.stream().map(Account::debitMinor).reduce(BigInteger.ZERO, BigInteger::add),
                accounts.stream().map(Account::creditMinor).reduce(BigInteger.ZERO, BigInteger::add));
    }
}
