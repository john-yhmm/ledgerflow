package io.ledgerflow.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.ledger.TrialBalance.Account;
import io.ledgerflow.ledger.TrialBalance.AccountType;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

class TrialBalanceTest {

    /** The numbers do not balance on purpose. A trial balance must show that and not hide it. */
    @Test
    void debits_and_credits_are_added_separately() {
        var receivable = Account.of("1100", "Provider receivable", AccountType.ASSET, big(300), big(100));
        var held = Account.of("2100", "Order funds held", AccountType.LIABILITY, big(0), big(150));

        var balance = TrialBalance.of(List.of(receivable, held));

        assertThat(balance.totalDebitMinor()).isEqualTo(big(300));
        assertThat(balance.totalCreditMinor()).isEqualTo(big(250));
    }

    @Test
    void a_balance_is_positive_on_the_normal_side_of_the_account() {
        assertThat(Account.of("1", "a", AccountType.ASSET, big(300), big(100)).balanceMinor())
                .isEqualTo(big(200));
        assertThat(Account.of("2", "b", AccountType.EXPENSE, big(300), big(100)).balanceMinor())
                .isEqualTo(big(200));
        assertThat(Account.of("3", "c", AccountType.LIABILITY, big(300), big(100))
                        .balanceMinor())
                .isEqualTo(big(-200));
        assertThat(Account.of("4", "d", AccountType.REVENUE, big(300), big(100)).balanceMinor())
                .isEqualTo(big(-200));
    }

    private static BigInteger big(long amount) {
        return BigInteger.valueOf(amount);
    }
}
