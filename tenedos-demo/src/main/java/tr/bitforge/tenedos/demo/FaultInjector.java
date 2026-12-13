package tr.bitforge.tenedos.demo;

import org.springframework.stereotype.Component;

/** Mutable fault-injection state applied to {@code /api/**} by {@link FaultFilter}. */
@Component
public class FaultInjector {

    private volatile long delayMillis;
    private volatile double failureRate;
    private volatile int failureStatus = 503;

    public record Snapshot(long delayMillis, double failureRate, int failureStatus) {
    }

    public void configure(long delayMillis, double failureRate, int failureStatus) {
        this.delayMillis = Math.clamp(delayMillis, 0, 60_000);
        this.failureRate = Math.clamp(failureRate, 0.0, 1.0);
        this.failureStatus = failureStatus >= 400 && failureStatus <= 599 ? failureStatus : 503;
    }

    public void clear() {
        this.delayMillis = 0;
        this.failureRate = 0;
    }

    public long delayMillis() {
        return delayMillis;
    }

    public double failureRate() {
        return failureRate;
    }

    public int failureStatus() {
        return failureStatus;
    }

    public Snapshot snapshot() {
        return new Snapshot(delayMillis, failureRate, failureStatus);
    }
}
