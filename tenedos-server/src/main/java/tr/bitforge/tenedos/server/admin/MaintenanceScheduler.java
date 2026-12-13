package tr.bitforge.tenedos.server.admin;

import tr.bitforge.tenedos.core.engine.AdaptiveEngine;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Drives time-based state machines: ejection expiry and active health checks. */
@Component
public class MaintenanceScheduler {

    private final AdaptiveEngine engine;
    private final ActiveHealthChecker healthChecker;

    public MaintenanceScheduler(AdaptiveEngine engine, ActiveHealthChecker healthChecker) {
        this.engine = engine;
        this.healthChecker = healthChecker;
    }

    @Scheduled(fixedDelayString = "${tenedos.engine.maintenance-interval-millis:500}")
    public void maintain() {
        engine.maintenance();
    }

    @Scheduled(fixedDelayString = "${tenedos.engine.health-check-interval-millis:5000}",
            initialDelayString = "${tenedos.engine.health-check-interval-millis:5000}")
    public void healthChecks() {
        healthChecker.checkAll();
    }
}
