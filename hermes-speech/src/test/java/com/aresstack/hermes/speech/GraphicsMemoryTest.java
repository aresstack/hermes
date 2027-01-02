package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphicsMemoryTest {
    @Test
    void writesBytesAsTheUserReadsThem() {
        assertEquals("6,8 GB", GraphicsMemory.gigabytes(7_301_444_403L));
        assertEquals("0,0 GB", GraphicsMemory.gigabytes(0));
        assertEquals("16,0 GB", GraphicsMemory.gigabytes(16L << 30));
    }

    @Test
    void whatIsFreeIsWhatIsNotUsed() {
        assertEquals(6L << 30, new GraphicsMemory.Use(10L << 30, 16L << 30).free());
    }

    @Test
    void aMachineWithoutTheCardsToolIsNotWatchedAndSaysSo() {
        // Where the tool is there, the numbers are real; where it is not, nothing is claimed.
        GraphicsMemory.Use now = GraphicsMemory.now();
        try (GraphicsMemory.Watch watch = new GraphicsMemory.Watch()) {
            if (now == null) {
                assertEquals(null, watch.before());
                assertEquals(-1, watch.peak());
            } else {
                assertTrue(watch.peak() >= 0 && watch.before().total() >= watch.before().used());
            }
        }
    }
}
