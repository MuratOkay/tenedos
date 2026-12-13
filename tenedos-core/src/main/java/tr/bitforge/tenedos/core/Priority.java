package tr.bitforge.tenedos.core;

import java.util.Locale;

/**
 * Request criticality. When a route is saturated, low priority work is shed first while
 * high priority work is allowed to borrow into a small overshoot of the adaptive limit.
 *
 * <p>Clients set this with the {@code x-tenedos-priority} header.</p>
 */
public enum Priority {

    LOW,
    DEFAULT,
    HIGH;

    public static Priority fromHeader(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "low", "background", "bulk" -> LOW;
            case "high", "critical", "interactive" -> HIGH;
            default -> DEFAULT;
        };
    }

    public String headerValue() {
        return switch (this) {
            case LOW -> "low";
            case HIGH -> "high";
            case DEFAULT -> "default";
        };
    }
}
