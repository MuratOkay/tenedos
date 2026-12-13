package tr.bitforge.tenedos.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Fault-injecting upstream used by the demo and the chaos script. Every behaviour that makes a
 * naive round-robin proxy fall over — latency, 5xx, CPU burn, slow gRPC — is available on demand.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class DemoBackendApplication {

    public static void main(String[] args) {
        SpringApplication.run(DemoBackendApplication.class, args);
    }
}
