package tr.bitforge.tenedos.demo;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

@RestController
public class DemoController {

    private final String instance;
    private final TrafficCounters counters;

    public DemoController(@Value("${demo.instance:backend}") String instance, TrafficCounters counters) {
        this.instance = instance;
        this.counters = counters;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "UP", "instance", instance);
    }

    @GetMapping("/api/orders/{id}")
    public Map<String, Object> order(@PathVariable String id) {
        return body("order", id);
    }

    @PostMapping("/api/orders")
    public Map<String, Object> create(@RequestBody(required = false) String payload) {
        Map<String, Object> response = body("created", "new");
        response.put("receivedBytes", payload == null ? 0 : payload.length());
        return response;
    }

    @GetMapping("/api/slow")
    public Map<String, Object> slow(@RequestParam(defaultValue = "200") long delayMs)
            throws InterruptedException {
        Thread.sleep(Math.clamp(delayMs, 0, 60_000));
        Map<String, Object> response = body("slow", "done");
        response.put("delayMs", delayMs);
        return response;
    }

    @GetMapping("/api/flaky")
    public ResponseEntity<Map<String, Object>> flaky(
            @RequestParam(defaultValue = "0.5") double failureRate,
            @RequestParam(defaultValue = "500") int status) {
        if (ThreadLocalRandom.current().nextDouble() < failureRate) {
            return ResponseEntity.status(HttpStatus.valueOf(status))
                    .body(Map.of("error", "injected failure", "instance", instance));
        }
        return ResponseEntity.ok(body("flaky", "ok"));
    }

    @GetMapping("/api/cpu")
    public Map<String, Object> cpu(@RequestParam(defaultValue = "50") long burnMs) {
        long end = System.nanoTime() + Math.clamp(burnMs, 0, 5_000) * 1_000_000L;
        double sink = 0;
        while (System.nanoTime() < end) {
            sink += Math.sqrt(sink + 1);
        }
        Map<String, Object> response = body("cpu", "burned");
        response.put("burnMs", burnMs);
        response.put("sink", sink);
        return response;
    }

    @GetMapping("/shadow/stats")
    public Map<String, Object> shadowStats() {
        return Map.of("instance", instance, "totalRequests", counters.total(),
                "shadowRequests", counters.shadow());
    }

    @PostMapping("/shadow/reset")
    public Map<String, Object> shadowReset() {
        counters.reset();
        return Map.of("instance", instance, "reset", true);
    }

    @RequestMapping("/api/lb")
    public Map<String, Object> loadBalancerProbe() {
        return body("lb", "probe");
    }

    private Map<String, Object> body(String kind, String id) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("instance", instance);
        response.put("kind", kind);
        response.put("id", id);
        response.put("timestamp", System.currentTimeMillis());
        return response;
    }
}
