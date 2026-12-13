package tr.bitforge.tenedos.core.limit;

/**
 * Time-bounded ring of RTT samples (monotonic nanos). Samples are kept in insertion order so
 * eviction only ever advances the oldest pointer; reads scan the live region.
 */
public final class SlidingTimeWindow {

    private final int capacity;
    private final long windowNanos;
    private final long[] times;
    private final long[] values;
    private int head;
    private int size;
    private long lastNow;

    public SlidingTimeWindow(int capacity, long windowNanos) {
        if (capacity < 2) {
            throw new IllegalArgumentException("capacity must be >= 2");
        }
        if (windowNanos <= 0) {
            throw new IllegalArgumentException("windowNanos must be > 0");
        }
        this.capacity = capacity;
        this.windowNanos = windowNanos;
        this.times = new long[capacity];
        this.values = new long[capacity];
    }

    public synchronized void add(long nowNanos, long value) {
        if (value <= 0) {
            return;
        }
        lastNow = nowNanos;
        if (size == capacity) {
            times[head] = nowNanos;
            values[head] = value;
            head = (head + 1) % capacity;
        } else {
            int idx = (head + size) % capacity;
            times[idx] = nowNanos;
            values[idx] = value;
            size++;
        }
        evict(nowNanos);
    }

    private void evict(long nowNanos) {
        long cutoff = nowNanos - windowNanos;
        while (size > 0 && times[head] <= cutoff) {
            head = (head + 1) % capacity;
            size--;
        }
    }

    public synchronized int size() {
        evict(lastNow);
        return size;
    }

    public synchronized long min() {
        evict(lastNow);
        long min = Long.MAX_VALUE;
        for (int i = 0; i < size; i++) {
            min = Math.min(min, values[(head + i) % capacity]);
        }
        return size == 0 ? 0 : min;
    }

    public synchronized long max() {
        evict(lastNow);
        long max = Long.MIN_VALUE;
        for (int i = 0; i < size; i++) {
            max = Math.max(max, values[(head + i) % capacity]);
        }
        return size == 0 ? 0 : max;
    }

    public synchronized double mean() {
        evict(lastNow);
        if (size == 0) {
            return 0;
        }
        long sum = 0;
        for (int i = 0; i < size; i++) {
            sum += values[(head + i) % capacity];
        }
        return (double) sum / size;
    }

    public synchronized void clear() {
        head = 0;
        size = 0;
    }
}
