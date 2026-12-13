package tr.bitforge.tenedos.server.netty;

import tr.bitforge.tenedos.core.engine.Attempt;
import tr.bitforge.tenedos.server.upstream.UpstreamClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * Shadow traffic dispatcher.
 *
 * <p>Mirrored calls are fire-and-forget and isolated from the primary path: a bounded queue drops
 * shadow requests instead of applying backpressure, the response is discarded, and no limiter or
 * breaker state is consumed. This is what makes "mirror 10% of traffic to the canary" safe to run
 * in production.</p>
 */
@Component
public class MirrorDispatcher {

    private static final Logger log = LoggerFactory.getLogger(MirrorDispatcher.class);

    private final UpstreamClient client;
    private final ThreadPoolExecutor executor;
    private final LongAdder sent = new LongAdder();
    private final LongAdder dropped = new LongAdder();

    public MirrorDispatcher(UpstreamClient client) {
        this.client = client;
        this.executor = new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(512),
                runnable -> {
                    Thread thread = new Thread(runnable, "tenedos-mirror");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** @return true when the mirror was queued, false when it was dropped. */
    public boolean dispatch(Attempt attempt, PreparedRequest prepared, Duration timeout) {
        if (attempt.mirrorEndpoint() == null) {
            return false;
        }
        URI target = attempt.mirrorEndpoint().resolve(prepared.request().path());
        Map<String, List<String>> headers = new LinkedHashMap<>(prepared.headers());
        headers.computeIfAbsent("x-tenedos-shadow", key -> new ArrayList<>()).add("true");
        try {
            executor.execute(() -> {
                try {
                    client.send(target, prepared.method(), headers, prepared.body(), timeout,
                                    prepared.request().requestId(), 1)
                            .whenComplete((response, error) -> {
                                if (error != null) {
                                    dropped.increment();
                                    log.debug("mirror to {} failed: {}", target, error.toString());
                                } else {
                                    sent.increment();
                                    response.close();
                                }
                            });
                } catch (RuntimeException e) {
                    dropped.increment();
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            dropped.increment();
            return false;
        }
    }

    public long sent() {
        return sent.sum();
    }

    public long dropped() {
        return dropped.sum();
    }
}
