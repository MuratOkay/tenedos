package tr.bitforge.tenedos.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Adaptive HTTP/3 &amp; gRPC load-shedding reverse proxy.
 *
 * <p>Control plane: Spring MVC on Tomcat (admin API, Actuator, Micrometer).
 * Data plane: Netty 4.1 with TLS/ALPN for HTTP/1.1 + HTTP/2, QUIC/HTTP/3 on UDP,
 * and grpc-java's shaded Netty server for gRPC.</p>
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class TenedosApplication {

    public static void main(String[] args) {
        SpringApplication.run(TenedosApplication.class, args);
    }
}
