package tr.bitforge.tenedos.core.cluster;

import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Built-in balancers. {@code P2C} is the default: it samples two candidates and sends to the one
 * with fewer in-flight requests per unit of weight. Combined with the adaptive limiter this keeps
 * a slow host from accumulating a queue, because its in-flight count is the queue.
 */
public final class LoadBalancers {

    private LoadBalancers() {
    }

    public enum Strategy {
        P2C,
        ROUND_ROBIN,
        RANDOM,
        LEAST_RESPONSE_TIME;

        public LoadBalancer create() {
            return switch (this) {
                case P2C -> new PowerOfTwoChoices();
                case ROUND_ROBIN -> new RoundRobin();
                case RANDOM -> new RandomPick();
                case LEAST_RESPONSE_TIME -> new LeastResponseTime();
            };
        }

        public static Strategy from(String raw) {
            if (raw == null || raw.isBlank()) {
                return P2C;
            }
            return valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT).replace('-', '_'));
        }
    }

    static final class PowerOfTwoChoices implements LoadBalancer {

        @Override
        public Endpoint pick(List<Endpoint> candidates, Random random) {
            int size = candidates.size();
            if (size == 1) {
                return candidates.get(0);
            }
            Endpoint first = candidates.get(random.nextInt(size));
            Endpoint second = candidates.get(random.nextInt(size));
            for (int i = 0; second == first && i < 4; i++) {
                second = candidates.get(random.nextInt(size));
            }
            if (second == first) {
                return first;
            }
            double firstScore = score(first);
            double secondScore = score(second);
            if (firstScore < secondScore) {
                return first;
            }
            if (secondScore < firstScore) {
                return second;
            }
            double firstRtt = first.ewmaRttNanos();
            double secondRtt = second.ewmaRttNanos();
            if (firstRtt <= 0 && secondRtt <= 0) {
                return first;
            }
            // Unknown latency must be explored, otherwise an endpoint that never receives traffic can
            // never be measured (and a recovered host would stay starved forever).
            if (firstRtt <= 0) {
                return first;
            }
            if (secondRtt <= 0) {
                return second;
            }
            return firstRtt <= secondRtt ? first : second;
        }

        private static double score(Endpoint endpoint) {
            return (endpoint.inFlight() + 1.0) / endpoint.weight();
        }

        @Override
        public String strategy() {
            return "p2c";
        }
    }

    static final class RoundRobin implements LoadBalancer {

        private final AtomicInteger counter = new AtomicInteger();

        @Override
        public Endpoint pick(List<Endpoint> candidates, Random random) {
            int index = Math.floorMod(counter.getAndIncrement(), candidates.size());
            return candidates.get(index);
        }

        @Override
        public String strategy() {
            return "round_robin";
        }
    }

    static final class RandomPick implements LoadBalancer {

        @Override
        public Endpoint pick(List<Endpoint> candidates, Random random) {
            return candidates.get(random.nextInt(candidates.size()));
        }

        @Override
        public String strategy() {
            return "random";
        }
    }

    static final class LeastResponseTime implements LoadBalancer {

        @Override
        public Endpoint pick(List<Endpoint> candidates, Random random) {
            Endpoint best = null;
            double bestScore = Double.MAX_VALUE;
            for (Endpoint candidate : candidates) {
                double rtt = candidate.ewmaRttNanos();
                if (rtt <= 0) {
                    return candidate; // unknown latency: probe it
                }
                double score = rtt * (candidate.inFlight() + 1.0);
                if (score < bestScore) {
                    bestScore = score;
                    best = candidate;
                }
            }
            return best;
        }

        @Override
        public String strategy() {
            return "least_response_time";
        }
    }
}
