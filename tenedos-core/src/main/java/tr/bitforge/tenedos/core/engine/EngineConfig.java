package tr.bitforge.tenedos.core.engine;

/** Proxy-wide admission settings. */
public record EngineConfig(int globalMaxConcurrency, double globalLowPriorityFactor) {

    public EngineConfig {
        if (globalMaxConcurrency < 1) {
            throw new IllegalArgumentException("globalMaxConcurrency must be >= 1");
        }
        if (globalLowPriorityFactor <= 0 || globalLowPriorityFactor > 1) {
            throw new IllegalArgumentException("globalLowPriorityFactor must be in (0,1]");
        }
    }

    public static EngineConfig defaults() {
        return new EngineConfig(512, 0.5);
    }
}
