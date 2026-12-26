package ch.duartesantos.opengym;

import static org.junit.Assert.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/** The standard BLE heart rate measurement (BleHeartRateParser) and its ring of samples. */
public class BleHeartRateParserTest {
    private static int bpm(int... value) {
        byte[] bytes = new byte[value.length];
        for (int i = 0; i < value.length; i++) bytes[i] = (byte) value[i];
        return BleHeartRateParser.parseBpm(bytes);
    }

    // The measurement: a flags byte, then the count.

    @Test
    public void anEightBitCountIsTheSecondByte() {
        assertEquals(80, bpm(0x00, 0x50));
        assertEquals(120, bpm(0x00, 0x78));
        // Signed on the wire (a byte), unsigned in the count.
        assertEquals(160, bpm(0x00, 0xA0));
        assertEquals(250, bpm(0x00, 0xFA));
    }

    @Test
    public void theOtherFlagBitsLeaveAnEightBitCountAlone() {
        // Bit 1 and 2: sensor contact. Bit 3: an energy-expended field follows. Bit 4: RR intervals
        // follow. Only bit 0 says how wide the count is; the rest describe fields after it.
        assertEquals(80, bpm(0x10, 0x50));
        assertEquals(80, bpm(0x08, 0x50, 0x10, 0x27));
        assertEquals(80, bpm(0x06, 0x50));
        assertEquals(80, bpm(0x16, 0x50, 0x20, 0x00, 0x1F, 0x00));
        assertEquals(80, bpm(0x1E, 0x50, 0xFF, 0xFF, 0x03, 0xE8, 0x20, 0x00, 0x1F, 0x00));
        // Every bit but the first, with a second byte that would read as another count.
        assertEquals(80, bpm(0x1E, 0x50, 0x00, 0x00, 0x03, 0xE8));
    }

    @Test
    public void aSixteenBitCountIsLittleEndian() {
        assertEquals(64, bpm(0x01, 0x40, 0x00));
        assertEquals(70, bpm(0x01, 0x46, 0x00));
        // Read the other way round 0x0040 would be 16384 and 0x0046 17990: both over 250.
        assertEquals(250, bpm(0x01, 0xFA, 0x00));
        assertEquals(200, bpm(0x01, 0xC8, 0x00));
    }

    @Test
    public void aSixteenBitCountAboveThePlausibleRangeIsNoReading() {
        // 0x012C is 300.
        assertEquals(-1, bpm(0x01, 0x2C, 0x01));
        // 0x0100 is 256: the high byte is not dropped and the count not read as 8 bits.
        assertEquals(-1, bpm(0x01, 0x00, 0x01));
        assertEquals(-1, bpm(0x01, 0xFF, 0xFF));
    }

    @Test
    public void aSixteenBitCountCutShortIsNoReading() {
        // Flags say two bytes of count, one came: the count is not guessed from the one.
        assertEquals(-1, bpm(0x01, 0x40));
        assertEquals(-1, bpm(0x01, 0x50));
    }

    @Test
    public void nothingShortOfAFlagsByteAndACountIsNoReading() {
        assertEquals(-1, BleHeartRateParser.parseBpm(null));
        assertEquals(-1, bpm(new int[0]));
        assertEquals(-1, bpm(0x00));
        assertEquals(-1, bpm(0x01));
    }

    @Test
    public void theCountHasToBeAPlausiblePulse() {
        // The bounds of lib/heart-rate.js, both in.
        assertEquals(25, bpm(0x00, 25));
        assertEquals(250, bpm(0x00, 250));
        assertEquals(25, bpm(0x01, 25, 0x00));
        assertEquals(250, bpm(0x01, 250, 0x00));
        // One past either end, and a sensor that says nothing.
        assertEquals(-1, bpm(0x00, 24));
        assertEquals(-1, bpm(0x00, 251));
        assertEquals(-1, bpm(0x00, 0));
        assertEquals(-1, bpm(0x01, 24, 0x00));
        assertEquals(-1, bpm(0x01, 251, 0x00));
        assertEquals(-1, bpm(0x01, 0, 0x00));
    }

    @Test
    public void theUuidsAreTheOnesOfTheStandard() {
        assertEquals("0000180d-0000-1000-8000-00805f9b34fb", BleHeartRateParser.HEART_RATE_SERVICE_UUID.toString());
        assertEquals("00002a37-0000-1000-8000-00805f9b34fb", BleHeartRateParser.HEART_RATE_MEASUREMENT_UUID.toString());
        assertEquals("00002902-0000-1000-8000-00805f9b34fb", BleHeartRateParser.CCCD_UUID.toString());
    }

    // The ring of samples.

    @Test
    public void theRingKeepsWhatWasAddedNewestLast() {
        BleHeartRateParser.SampleBuffer buffer = new BleHeartRateParser.SampleBuffer();
        assertEquals(0, buffer.size());
        assertNull(buffer.latest());
        buffer.add(1_000, 80);
        buffer.add(2_000, 85);
        buffer.add(3_000, 90);
        assertEquals(3, buffer.size());
        assertArrayEquals(new long[] {3_000, 90}, buffer.latest());
        assertEquals(3, buffer.since(0).size());
        assertArrayEquals(new long[] {1_000, 80}, buffer.since(0).get(0));
        assertArrayEquals(new long[] {2_000, 85}, buffer.since(0).get(1));
        assertArrayEquals(new long[] {3_000, 90}, buffer.since(0).get(2));
    }

    @Test
    public void theRingDropsReadingsOutsideThePlausibleRange() {
        BleHeartRateParser.SampleBuffer buffer = new BleHeartRateParser.SampleBuffer();
        buffer.add(1_000, 24);
        buffer.add(2_000, 251);
        buffer.add(3_000, -1);
        buffer.add(4_000, 0);
        assertEquals(0, buffer.size());
        assertNull(buffer.latest());
        assertTrue(buffer.since(0).isEmpty());
        // Dropped readings take no place: the next ones are the first ones.
        buffer.add(5_000, 25);
        buffer.add(6_000, 250);
        assertEquals(2, buffer.size());
        assertArrayEquals(new long[] {5_000, 25}, buffer.since(0).get(0));
        assertArrayEquals(new long[] {6_000, 250}, buffer.latest());
    }

    @Test
    public void theRingKeepsARepeatedReadingAsRepeated() {
        // No thinning: a strap that says the same twice at the same millisecond is two readings.
        BleHeartRateParser.SampleBuffer buffer = new BleHeartRateParser.SampleBuffer();
        buffer.add(1_000, 80);
        buffer.add(1_000, 80);
        buffer.add(1_000, 80);
        assertEquals(3, buffer.size());
        assertEquals(3, buffer.since(1_000).size());
    }

    @Test
    public void sinceHandsOutOnlyReadingsFromThatMomentOn() {
        BleHeartRateParser.SampleBuffer buffer = new BleHeartRateParser.SampleBuffer();
        for (int i = 0; i < 5; i++) buffer.add(i * 1_000L, 80 + i);
        assertEquals(5, buffer.since(0).size());
        // From that moment on, that moment included.
        assertEquals(3, buffer.since(2_000).size());
        assertArrayEquals(new long[] {2_000, 82}, buffer.since(2_000).get(0));
        assertArrayEquals(new long[] {4_000, 84}, buffer.since(2_000).get(2));
        assertEquals(1, buffer.since(4_000).size());
        assertTrue(buffer.since(4_001).isEmpty());
        assertTrue(buffer.since(Long.MAX_VALUE).isEmpty());
    }

    @Test
    public void whatTheRingHandsOutAreCopies() {
        BleHeartRateParser.SampleBuffer buffer = new BleHeartRateParser.SampleBuffer();
        buffer.add(1_000, 80);
        long[] first = buffer.since(0).get(0);
        long[] second = buffer.since(0).get(0);
        assertNotSame(first, second);
        assertNotSame(first, buffer.latest());
        assertNotSame(buffer.latest(), buffer.latest());
        // Writing over one leaves what the ring holds alone.
        first[1] = 24;
        assertArrayEquals(new long[] {1_000, 80}, buffer.latest());
    }

    @Test
    public void clearEmptiesTheRingForTheNextWorkout() {
        BleHeartRateParser.SampleBuffer buffer = new BleHeartRateParser.SampleBuffer(3);
        buffer.add(1_000, 80);
        buffer.add(2_000, 85);
        buffer.clear();
        assertEquals(0, buffer.size());
        assertNull(buffer.latest());
        assertTrue(buffer.since(Long.MIN_VALUE).isEmpty());
        // It starts as a ring from the beginning again, wherever it stood.
        for (int i = 1; i <= 5; i++) buffer.add(i * 1_000L, 80);
        assertEquals(3, buffer.size());
        assertArrayEquals(new long[] {5_000, 80}, buffer.since(0).get(2));
        // Clearing an empty ring is nothing.
        buffer.clear();
        buffer.clear();
        assertEquals(0, buffer.size());
    }

    @Test
    public void aFullRingLetsTheOldestReadingGo() {
        BleHeartRateParser.SampleBuffer buffer = new BleHeartRateParser.SampleBuffer(3);
        for (int i = 1; i <= 5; i++) buffer.add(i * 1_000L, 70 + i);
        assertEquals(3, buffer.size());
        assertArrayEquals(new long[] {5_000, 75}, buffer.latest());
        assertEquals(3, buffer.since(0).size());
        assertArrayEquals(new long[] {3_000, 73}, buffer.since(0).get(0));
        assertArrayEquals(new long[] {4_000, 74}, buffer.since(0).get(1));
        assertArrayEquals(new long[] {5_000, 75}, buffer.since(0).get(2));
        // Up to its capacity nothing goes; from the first reading over, one per reading.
        BleHeartRateParser.SampleBuffer edge = new BleHeartRateParser.SampleBuffer(3);
        edge.add(1, 80);
        edge.add(2, 80);
        edge.add(3, 80);
        assertEquals(3, edge.since(0).size());
        edge.add(4, 80);
        assertEquals(3, edge.since(0).size());
        assertEquals(2, edge.since(0).get(0)[0]);
    }

    @Test
    public void theRingGoesRoundMoreThanOnceKeepingOnlyTheNewest() {
        BleHeartRateParser.SampleBuffer buffer = new BleHeartRateParser.SampleBuffer(3);
        for (int i = 1; i <= 8; i++) buffer.add(i * 1_000L, 70 + i);
        assertEquals(3, buffer.size());
        assertArrayEquals(new long[] {8_000, 78}, buffer.latest());
        long[][] kept = buffer.since(Long.MIN_VALUE).toArray(new long[0][]);
        assertEquals(3, kept.length);
        assertArrayEquals(new long[] {6_000, 76}, kept[0]);
        assertArrayEquals(new long[] {7_000, 77}, kept[1]);
        assertArrayEquals(new long[] {8_000, 78}, kept[2]);
        // A reading the ring let go is not back for an earlier since.
        assertEquals(2, buffer.since(7_000).size());
        assertEquals(0, buffer.since(9_000).size());
    }

    @Test
    public void aDroppedReadingDoesNotPushOneOut() {
        BleHeartRateParser.SampleBuffer buffer = new BleHeartRateParser.SampleBuffer(2);
        buffer.add(1_000, 80);
        buffer.add(2_000, 0);
        buffer.add(3_000, 85);
        assertEquals(2, buffer.size());
        assertArrayEquals(new long[] {1_000, 80}, buffer.since(0).get(0));
        assertArrayEquals(new long[] {3_000, 85}, buffer.since(0).get(1));
    }

    @Test
    public void aRingOfOneHoldsTheLastReading() {
        BleHeartRateParser.SampleBuffer buffer = new BleHeartRateParser.SampleBuffer(1);
        buffer.add(1_000, 80);
        buffer.add(2_000, 85);
        assertEquals(1, buffer.size());
        assertArrayEquals(new long[] {2_000, 85}, buffer.latest());
        assertArrayEquals(new long[] {2_000, 85}, buffer.since(0).get(0));
    }

    @Test
    public void theDefaultRingHoldsFourHoursOfAReadingASecond() {
        assertEquals(4 * 60 * 60, BleHeartRateParser.DEFAULT_CAPACITY);
        assertEquals(0, new BleHeartRateParser.SampleBuffer().size());
    }

    @Test
    public void aRingNeedsRoomForAReading() {
        try {
            new BleHeartRateParser.SampleBuffer(0);
            fail("a ring of 0 was made");
        } catch (IllegalArgumentException expected) {
            // the one ring that could not hold a reading
        }
        try {
            new BleHeartRateParser.SampleBuffer(-5);
            fail("a ring of -5 was made");
        } catch (IllegalArgumentException expected) {
            // as above
        }
    }

    @Test
    public void fourWritersAndAReaderAgreeOnEveryReading() throws Exception {
        final BleHeartRateParser.SampleBuffer buffer = new BleHeartRateParser.SampleBuffer(100_000);
        final int writers = 4;
        final int perWriter = 25_000;
        final int total = writers * perWriter;
        final AtomicBoolean writing = new AtomicBoolean(true);
        final AtomicInteger reads = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread[] threads = new Thread[writers];
        for (int t = 0; t < writers; t++) {
            // Each writer owns its own stretch of times, so every reading can be told apart.
            final int base = t * perWriter;
            threads[t] = new Thread(() -> {
                try {
                    for (int i = 0; i < perWriter; i++) buffer.add(base + i, BleHeartRateParser.MIN_BPM + ((base + i) % 226));
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                }
            });
        }
        final CountDownLatch readerGoing = new CountDownLatch(1);
        Thread reader = new Thread(() -> {
            // Only what leaves the ring alone. clear() belongs to no test that counts.
            readerGoing.countDown();
            while (writing.get()) {
                try {
                    long[] latest = buffer.latest();
                    if (latest != null) wellFormed(latest);
                    int size = buffer.size();
                    assertTrue("size " + size, size >= 0 && size <= total);
                    for (long[] sample : buffer.since(Long.MIN_VALUE)) wellFormed(sample);
                    reads.incrementAndGet();
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                }
                Thread.yield();
            }
        });
        // The reader reads before a single reading is written, and goes on while they are.
        reader.start();
        readerGoing.await();
        for (Thread t : threads) t.start();
        for (Thread t : threads) t.join();
        writing.set(false);
        reader.join();
        if (failure.get() != null) throw new AssertionError("a thread failed", failure.get());
        assertTrue("the reader read " + reads.get() + " times", reads.get() > 0);
        assertEquals(total, buffer.size());
        // Every reading exactly once, in whatever order the four writers got there.
        boolean[] seen = new boolean[total];
        long[][] all = buffer.since(Long.MIN_VALUE).toArray(new long[0][]);
        assertEquals(total, all.length);
        for (long[] sample : all) {
            wellFormed(sample);
            assertFalse("twice: " + sample[0], seen[(int) sample[0]]);
            seen[(int) sample[0]] = true;
            assertEquals(BleHeartRateParser.MIN_BPM + (sample[0] % 226), sample[1]);
        }
    }

    @Test
    public void hrRecoveryFiresOnceWithinWindowAndRespectsGuards() {
        long start = 100_000L;
        long end = 220_000L;
        // Too early (within 20s post-set spike window).
        assertFalse(RestAlert.shouldFireHrRecovery(110, start + 10_000L, start, end, 120, 0L));
        // Too close to the end (<10s left).
        assertFalse(RestAlert.shouldFireHrRecovery(110, end - 5_000L, start, end, 120, 0L));
        // Still above threshold.
        assertFalse(RestAlert.shouldFireHrRecovery(125, start + 40_000L, start, end, 120, 0L));
        // Disabled (target 0).
        assertFalse(RestAlert.shouldFireHrRecovery(105, start + 40_000L, start, end, 0, 0L));
        // Valid trigger inside window.
        assertTrue(RestAlert.shouldFireHrRecovery(118, start + 40_000L, start, end, 120, 0L));
        // Never fires twice for the same rest end.
        assertFalse(RestAlert.shouldFireHrRecovery(110, start + 50_000L, start, end, 120, end));
    }

    private static void wellFormed(long[] sample) {
        assertEquals(2, sample.length);
        assertTrue("bpm " + sample[1], sample[1] >= BleHeartRateParser.MIN_BPM && sample[1] <= BleHeartRateParser.MAX_BPM);
    }
}
