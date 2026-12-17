package io.ledgerflow.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.ledger.TrialBalance.Account;
import io.ledgerflow.ledger.TrialBalance.AccountType;
import java.util.List;
import org.junit.jupiter.api.Test;

class TrialBalanceTest {

    /** The numbers do not balance on purpose. A trial balance must show that and not hide it. */
    @Test
    void debits_and_credits_are_added_separately() {
        var receivable = Account.of("1100", "Provider receivable", AccountType.ASSET, 300, 100);
        var held = Account.of("2100", "Order funds held", AccountType.LIABILITY, 0, 150);

        var balance = TrialBalance.of(List.of(receivable, held));

        assertThat(balance.totalDebitMinor()).isEqualTo(300);
        assertThat(balance.totalCreditMinor()).isEqualTo(250);
    }

    @Test
    void a_balance_is_positive_on_the_normal_side_of_the_account() {
        assertThat(Account.of("1", "a", AccountType.ASSET, 300, 100).balanceMinor())
                .isEqualTo(200);
        assertThat(Account.of("2", "b", AccountType.EXPENSE, 300, 100).balanceMinor())
                .isEqualTo(200);
        assertThat(Account.of("3", "c", AccountType.LIABILITY, 300, 100).balanceMinor())
                .isEqualTo(-200);
        assertThat(Account.of("4", "d", AccountType.REVENUE, 300, 100).balanceMinor())
                .isEqualTo(-200);
    }
}
