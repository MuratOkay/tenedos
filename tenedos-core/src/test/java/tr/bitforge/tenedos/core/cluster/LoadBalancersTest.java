package tr.bitforge.tenedos.core.cluster;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class LoadBalancersTest {

    private static Endpoint endpoint(String id) {
        return new Endpoint(id, URI.create("http://" + id + ":8080"), 1);
    }

    @Test
    void powerOfTwoChoicesShouldPreferIdleEndpoint() {
        Endpoint busy = endpoint("busy");
        Endpoint idle = endpoint("idle");
        for (int i = 0; i < 5; i++) {
            busy.onRequestStart();
        }

        LoadBalancer balancer = LoadBalancers.Strategy.P2C.create();
        for (int i = 0; i < 50; i++) {
            assertThat(balancer.pick(List.of(busy, idle), new Random(i))).isSameAs(idle);
        }
    }

    @Test
    void powerOfTwoChoicesShouldUseWeights() {
        Endpoint light = new Endpoint("light", URI.create("http://light:8080"), 0.1);
        Endpoint heavy = new Endpoint("heavy", URI.create("http://heavy:8080"), 10);
        for (int i = 0; i < 5; i++) {
            light.onRequestStart();
        }

        LoadBalancer balancer = LoadBalancers.Strategy.P2C.create();
        assertThat(balancer.pick(List.of(light, heavy), new Random(3))).isSameAs(heavy);
    }

    @Test
    void powerOfTwoChoicesShouldExploreEndpointsWithUnknownLatency() {
        Endpoint measured = endpoint("measured");
        Endpoint fresh = endpoint("fresh");
        measured.onRequestStart();
        measured.onSuccess(5_000_000);

        LoadBalancer balancer = LoadBalancers.Strategy.P2C.create();
        int freshPicks = 0;
        for (int i = 0; i < 100; i++) {
            if (balancer.pick(List.of(fresh, measured), new Random(i)) == fresh) {
                freshPicks++;
            }
        }
        // unknown latency must be explored, not starved, until it has been measured
        assertThat(freshPicks).isGreaterThan(80);
    }

    @Test
    void roundRobinShouldCycle() {
        Endpoint a = endpoint("a");
        Endpoint b = endpoint("b");
        Endpoint c = endpoint("c");
        LoadBalancer balancer = LoadBalancers.Strategy.ROUND_ROBIN.create();

        assertThat(balancer.pick(List.of(a, b, c), new Random())).isSameAs(a);
        assertThat(balancer.pick(List.of(a, b, c), new Random())).isSameAs(b);
        assertThat(balancer.pick(List.of(a, b, c), new Random())).isSameAs(c);
        assertThat(balancer.pick(List.of(a, b, c), new Random())).isSameAs(a);
    }

    @Test
    void leastResponseTimeShouldPreferFastEndpoint() {
        Endpoint fast = endpoint("fast");
        Endpoint slow = endpoint("slow");
        fast.onRequestStart();
        fast.onSuccess(5_000_000);
        slow.onRequestStart();
        slow.onSuccess(50_000_000);

        LoadBalancer balancer = LoadBalancers.Strategy.LEAST_RESPONSE_TIME.create();
        assertThat(balancer.pick(List.of(slow, fast), new Random(1))).isSameAs(fast);
    }

    @Test
    void randomShouldAlwaysReturnACandidate() {
        Endpoint a = endpoint("a");
        Endpoint b = endpoint("b");
        LoadBalancer balancer = LoadBalancers.Strategy.RANDOM.create();
        for (int i = 0; i < 20; i++) {
            assertThat(balancer.pick(List.of(a, b), new Random(i))).isIn(a, b);
        }
    }
}
