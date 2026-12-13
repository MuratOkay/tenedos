package tr.bitforge.tenedos.core;

/**
 * Monotonic time source. Every algorithm in this module takes a {@link Clock} so that
 * windowing, ejections and limit decay can be tested deterministically.
 */
@FunctionalInterface
public interface Clock {

    /** @return monotonically increasing nanoseconds (never wall-clock time). */
    long nanoTime();

    static Clock system() {
        return System::nanoTime;
    }
}
