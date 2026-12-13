package tr.bitforge.tenedos.demo;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;

/** Applies latency and random failures to API calls, emulating a degrading backend. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class FaultFilter extends OncePerRequestFilter {

    private final FaultInjector injector;

    public FaultFilter(FaultInjector injector) {
        this.injector = injector;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        long delay = injector.delayMillis();
        if (delay > 0) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        double failureRate = injector.failureRate();
        if (failureRate > 0 && ThreadLocalRandom.current().nextDouble() < failureRate) {
            response.setStatus(injector.failureStatus());
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":\"injected failure\"}");
            return;
        }
        filterChain.doFilter(request, response);
    }
}
