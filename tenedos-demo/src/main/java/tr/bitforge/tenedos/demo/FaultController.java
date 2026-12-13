package tr.bitforge.tenedos.demo;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Runtime control of the fault injector, used by the chaos script. */
@RestController
@RequestMapping("/admin/faults")
public class FaultController {

    private final FaultInjector injector;

    public FaultController(FaultInjector injector) {
        this.injector = injector;
    }

    @GetMapping
    public FaultInjector.Snapshot get() {
        return injector.snapshot();
    }

    @PostMapping
    public FaultInjector.Snapshot configure(@RequestParam(defaultValue = "0") long delayMs,
                                            @RequestParam(defaultValue = "0") double failureRate,
                                            @RequestParam(defaultValue = "503") int status) {
        injector.configure(delayMs, failureRate, status);
        return injector.snapshot();
    }

    @DeleteMapping
    public FaultInjector.Snapshot clear() {
        injector.clear();
        return injector.snapshot();
    }
}
