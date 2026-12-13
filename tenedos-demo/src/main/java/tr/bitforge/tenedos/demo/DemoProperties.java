package tr.bitforge.tenedos.demo;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Typed configuration for the demo backend, mirroring the record-based {@code ProxyProperties}
 * used by the proxy itself. Declaring the defaults here (instead of scattering {@code @Value}
 * expressions) also lets {@code spring-boot-configuration-processor} publish the {@code demo.*}
 * keys as configuration metadata.
 */
@ConfigurationProperties(prefix = "demo")
public record DemoProperties(
        @DefaultValue("backend") String instance,
        @DefaultValue("9100") int grpcPort,
        @DefaultValue("true") boolean grpcEnabled) {
}
