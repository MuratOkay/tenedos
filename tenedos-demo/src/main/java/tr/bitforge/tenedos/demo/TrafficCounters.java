package tr.bitforge.tenedos.demo;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.concurrent.atomic.LongAdder;

/** Counts total and shadow (mirrored) requests so the demo can prove traffic mirroring worked. */
@Component
public class TrafficCounters implements WebMvcConfigurer, HandlerInterceptor {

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
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        total.increment();
        if (request.getHeader("x-tenedos-shadow") != null) {
            shadow.increment();
        }
        return true;
    }
}
