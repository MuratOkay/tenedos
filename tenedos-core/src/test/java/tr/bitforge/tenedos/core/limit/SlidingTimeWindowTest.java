package tr.bitforge.tenedos.core.limit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SlidingTimeWindowTest {

    private static final long MS = 1_000_000L;

    @Test
    void shouldEvictSamplesOutsideTheWindow() {
        SlidingTimeWindow window = new SlidingTimeWindow(8, 1_000 * MS);

        window.add(0, 10 * MS);
        window.add(500 * MS, 20 * MS);
        window.add(900 * MS, 30 * MS);

        assertThat(window.size()).isEqualTo(3);
        assertThat(window.min()).isEqualTo(10 * MS);
        assertThat(window.max()).isEqualTo(30 * MS);
        assertThat(window.mean()).isEqualTo(20 * MS);

        // t=1500ms: only samples newer than t=500ms survive (500 is exactly on the cutoff)
        window.add(1_500 * MS, 40 * MS);
        assertThat(window.size()).isEqualTo(2);
        assertThat(window.min()).isEqualTo(30 * MS);
    }

    @Test
    void shouldOverwriteOldestWhenCapacityIsReached() {
        SlidingTimeWindow window = new SlidingTimeWindow(3, 10_000 * MS);
        window.add(0, 100);
        window.add(1, 200);
        window.add(2, 300);
        window.add(3, 400);

        assertThat(window.size()).isEqualTo(3);
        assertThat(window.min()).isEqualTo(200);
        assertThat(window.max()).isEqualTo(400);
    }

    @Test
    void shouldIgnoreNonPositiveSamples() {
        SlidingTimeWindow window = new SlidingTimeWindow(4, 1_000 * MS);
        window.add(0, 0);
        window.add(0, -5);
        assertThat(window.size()).isZero();
        assertThat(window.min()).isZero();
        assertThat(window.mean()).isZero();
    }
}
