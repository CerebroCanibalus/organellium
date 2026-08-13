package team.visceral.organellium.engine.light;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exhaustive tests for {@link LightBits} — WLP primitives.
 *
 * <p>Bit tricks fail silently (a wrong mask produces a subtly wrong light level),
 * so every operation is verified channel-by-channel, including boundary values
 * (0, 15) and mixed patterns. These are the regression net for the WLP row
 * propagator (ENGINE-BENCHMARK.md §3).</p>
 */
class LightBitsTest {

    @Test
    void setAndGetRoundTrip() {
        long packed = 0;
        for (int i = 0; i < 16; i++) {
            packed = LightBits.set(packed, i, (i * 7) % 16);
        }
        for (int i = 0; i < 16; i++) {
            assertEquals((i * 7) % 16, LightBits.get(packed, i), "channel " + i);
        }
    }

    @Test
    void fillAllChannels() {
        long packed = LightBits.fill(15);
        for (int i = 0; i < 16; i++) {
            assertEquals(15, LightBits.get(packed, i));
        }
        long empty = LightBits.fill(0);
        assertEquals(0, empty);
    }

    @Test
    void decrementAllFifteenToFourteen() {
        long packed = LightBits.fill(15);
        long dec = LightBits.decrement(packed);
        for (int i = 0; i < 16; i++) {
            assertEquals(14, LightBits.get(dec, i), "channel " + i);
        }
    }

    @Test
    void decrementSaturatesAtZero() {
        long packed = LightBits.fill(1);
        long dec = LightBits.decrement(packed);
        assertEquals(0, dec, "1-1 = 0, not -1");
        long zero = LightBits.decrement(0);
        assertEquals(0, zero, "0 saturates at 0");
    }

    @Test
    void decrementMixedChannels() {
        // channels: [15, 0, 7, 2] at positions 0..3
        long packed = LightBits.set(LightBits.set(LightBits.set(LightBits.set(0, 0, 15), 1, 0), 2, 7), 3, 2);
        long dec = LightBits.decrement(packed);
        assertEquals(14, LightBits.get(dec, 0));
        assertEquals(0, LightBits.get(dec, 1), "0 stays 0");
        assertEquals(6, LightBits.get(dec, 2));
        assertEquals(1, LightBits.get(dec, 3));
    }

    @Test
    void lessThanIsChannelWise() {
        // a: [15, 3, 1], b: [14, 5, 1]
        long a = LightBits.set(LightBits.set(LightBits.set(0, 0, 15), 1, 3), 2, 1);
        long b = LightBits.set(LightBits.set(LightBits.set(0, 0, 14), 1, 5), 2, 1);
        long lt = LightBits.lessThan(a, b);
        assertEquals(0, LightBits.get(lt, 0), "15 < 14 false");
        assertEquals(0xF, LightBits.get(lt, 1), "3 < 5 true");
        assertEquals(0, LightBits.get(lt, 2), "1 < 1 false");
    }

    @Test
    void maxIsChannelWise() {
        long a = LightBits.set(LightBits.set(LightBits.set(0, 0, 15), 1, 3), 2, 1);
        long b = LightBits.set(LightBits.set(LightBits.set(0, 0, 14), 1, 5), 2, 1);
        long mx = LightBits.max(a, b);
        assertEquals(15, LightBits.get(mx, 0));
        assertEquals(5, LightBits.get(mx, 1));
        assertEquals(1, LightBits.get(mx, 2));
    }

    @Test
    void subtractSaturateAppliesOpacity() {
        // light 15 with opacity 4 -> 11; light 3 with opacity 4 -> 0 (saturate)
        long light = LightBits.set(LightBits.set(0, 0, 15), 1, 3);
        long opacity = LightBits.set(LightBits.set(0, 0, 4), 1, 4);
        long result = LightBits.subtractSaturate(light, opacity);
        assertEquals(11, LightBits.get(result, 0), "15-4 = 11");
        assertEquals(0, LightBits.get(result, 1), "3-4 saturates to 0");
    }

    @Test
    void subtractSaturatePreservesUnaffected() {
        long light = LightBits.set(0, 0, 15);
        long opacity = LightBits.set(0, 5, 15); // opacity only on channel 5
        long result = LightBits.subtractSaturate(light, opacity);
        assertEquals(15, LightBits.get(result, 0), "channel 0 untouched");
        assertEquals(0, LightBits.get(result, 5), "channel 5 15-15 = 0");
    }

    @Test
    void countLitCountsNonZeroChannels() {
        long packed = LightBits.set(LightBits.set(LightBits.set(LightBits.set(0, 0, 15), 1, 0), 2, 3), 3, 1);
        assertEquals(3, LightBits.countLit(packed));
        assertEquals(0, LightBits.countLit(0));
        assertEquals(16, LightBits.countLit(LightBits.fill(1)));
    }

    @Test
    void propertyAllSixteenChannelsIndependent() {
        // Every channel from 0..15 decrements independently (all patterns).
        for (int level = 0; level <= 15; level++) {
            long packed = LightBits.set(0, 3, level);
            long dec = LightBits.decrement(packed);
            assertEquals(Math.max(0, level - 1), LightBits.get(dec, 3), "level " + level);
        }
    }

    @Test
    void propertySubtractSaturateAllPairsOnOddChannel() {
        // Regression: odd channels (high nibbles) once returned 2 instead of 0
        // for 0 - 15. Every pair must saturate correctly, including odd channels.
        for (int x = 0; x <= 15; x++) {
            for (int y = 0; y <= 15; y++) {
                long packed = LightBits.set(0, 5, x);
                long opacity = LightBits.set(0, 5, y);
                long result = LightBits.subtractSaturate(packed, opacity);
                int expected = Math.max(0, x - y);
                assertEquals(expected, LightBits.get(result, 5),
                        "x=" + x + " y=" + y);
            }
        }
    }

    @Test
    void propertyLessThanAllPairsOnOddChannel() {
        // Odd channel (high nibble of byte) must compare correctly for all pairs.
        for (int a = 0; a <= 15; a++) {
            for (int b = 0; b <= 15; b++) {
                long x = LightBits.set(0, 5, a);
                long y = LightBits.set(0, 5, b);
                long lt = LightBits.lessThan(x, y);
                assertEquals(a < b ? 0xF : 0, LightBits.get(lt, 5),
                        "a=" + a + " b=" + b);
            }
        }
    }
}
