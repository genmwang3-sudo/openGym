package ch.duartesantos.opengym;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The standard BLE Heart Rate Service as plain Java, with nothing from android.*: it runs in a
 * JVM unit test with no phone. What a Heart Rate Measurement says (Bluetooth SIG 0x2A37), and
 * the last few hours of it. BleHeartRateService fills the buffer from its GATT callbacks; the
 * page reads it back with samples({ since }) whenever it wakes, so a frozen WebView loses no
 * beat.
 */
public final class BleHeartRateParser {
    /** Bluetooth SIG Heart Rate Service, 0x180D: what a heart rate sensor has, and usually advertises. */
    public static final UUID HEART_RATE_SERVICE_UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb");
    /** Bluetooth SIG Heart Rate Measurement, 0x2A37: the characteristic that notifies each reading. */
    public static final UUID HEART_RATE_MEASUREMENT_UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb");
    /** The Client Characteristic Configuration descriptor, 0x2902: written to switch notifications on. */
    public static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    // Outside this a reading is a strap that slipped or a glitch, not a pulse. The same bounds
    // as the page (BPM_MIN and BPM_MAX in lib/heart-rate.js), so what is kept here is what it draws.
    public static final int MIN_BPM = 25;
    public static final int MAX_BPM = 250;
    /** One reading a second for about four hours: more than any workout, and 170 KB of arrays. */
    public static final int DEFAULT_CAPACITY = 14400;

    private BleHeartRateParser() {}

    /**
     * The beats per minute in a Heart Rate Measurement value, or -1 when it is not one.
     *
     * <p>The first byte is flags. Bit 0 says whether the count that follows is 16 bits (little
     * endian) or 8; the other bits (sensor contact, energy expended, RR intervals) belong to
     * fields that come after it and are ignored here.
     */
    public static int parseBpm(byte[] value) {
        if (value == null || value.length < 2) return -1;
        int flags = value[0] & 0xFF;
        int bpm;
        if ((flags & 0x01) == 0) {
            bpm = value[1] & 0xFF;
        } else {
            if (value.length < 3) return -1;
            bpm = (value[1] & 0xFF) | ((value[2] & 0xFF) << 8);
        }
        if (bpm < MIN_BPM || bpm > MAX_BPM) return -1;
        return bpm;
    }

    /**
     * The readings so far, newest last, overwriting the oldest when full. Two fixed arrays and
     * a head index: nothing to sweep by the garbage collector while a workout runs.
     */
    public static final class SampleBuffer {
        private final long[] times;
        private final int[] rates;
        private final int capacity;
        // Where the oldest reading sits; the others follow, around the end of the arrays.
        private int head;
        private int count;

        public SampleBuffer() {
            this(DEFAULT_CAPACITY);
        }

        public SampleBuffer(int capacity) {
            if (capacity < 1) throw new IllegalArgumentException("capacity must be at least 1, was " + capacity);
            this.capacity = capacity;
            this.times = new long[capacity];
            this.rates = new int[capacity];
        }

        /** Adds a reading as it came; one out of range is dropped, the rest are never thinned or merged. */
        public synchronized void add(long atMs, int bpm) {
            if (bpm < MIN_BPM || bpm > MAX_BPM) return;
            int slot;
            if (count < capacity) {
                slot = (head + count) % capacity;
                count++;
            } else {
                // Full: the oldest reading is written over and the one after it becomes the oldest.
                slot = head;
                head = (head + 1) % capacity;
            }
            times[slot] = atMs;
            rates[slot] = bpm;
        }

        /** Every reading from {@code sinceMs} on, in the order they arrived, each a fresh [atMs, bpm]. */
        public synchronized List<long[]> since(long sinceMs) {
            List<long[]> out = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int slot = (head + i) % capacity;
                if (times[slot] >= sinceMs) out.add(new long[] {times[slot], rates[slot]});
            }
            return out;
        }

        /** The newest reading as a fresh [atMs, bpm], or null when there is none. */
        public synchronized long[] latest() {
            if (count == 0) return null;
            int slot = (head + count - 1) % capacity;
            return new long[] {times[slot], rates[slot]};
        }

        public synchronized void clear() {
            head = 0;
            count = 0;
        }

        public synchronized int size() {
            return count;
        }
    }
}
