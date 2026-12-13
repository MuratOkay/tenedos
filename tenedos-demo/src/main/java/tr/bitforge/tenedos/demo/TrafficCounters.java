package tr.bitforge.tenedos.demo;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.atomic.LongAdder;

/** Counts total and shadow (mirrored) requests so the demo can prove traffic mirroring worked. */
@Component
public class TrafficCounters extends OncePerRequestFilter {

    private final LongAdder total = new LongAdder();
    private final LongAdder shadow = new LongAdder();

    public long total() {
        return total.sum();
    }

    public long shadow() {
        return shadow.sum();
    }

    public void reset() {
        total.reset();
        shadow.reset();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        total.increment();
        if (request.getHeader("x-tenedos-shadow") != null) {
            shadow.increment();
        }
        filterChain.doFilter(request, response);
    }
}
