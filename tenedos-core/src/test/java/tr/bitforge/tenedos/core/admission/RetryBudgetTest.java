package tr.bitforge.tenedos.core.admission;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RetryBudgetTest {

    @Test
    void shouldStartWithASmallReserveAndRefillOnSuccess() {
        RetryBudget budget = new RetryBudget(0.2, 10);

        assertThat(budget.tryConsume()).isTrue();
        assertThat(budget.tryConsume()).isTrue();
        assertThat(budget.tryConsume()).isTrue();
        assertThat(budget.tryConsume()).isFalse();

        for (int i = 0; i < 5; i++) {
            budget.recordSuccess();
        }
        assertThat(budget.tokens()).isEqualTo(1.0);
        assertThat(budget.tryConsume()).isTrue();
        assertThat(budget.tryConsume()).isFalse();
    }

    @Test
    void shouldNeverExceedMaximumTokens() {
        RetryBudget budget = new RetryBudget(0.5, 4);
        for (int i = 0; i < 100; i++) {
            budget.recordSuccess();
        }
        assertThat(budget.tokens()).isEqualTo(4.0);
    }
}
