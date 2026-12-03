package com.serenesailing.hold;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class FaceCoverageTest {

    private static final double[][] FULL = {{0, 0, 0, 1, 1, 1}};
    private static final double[][] BOTTOM_SLAB = {{0, 0, 0, 1, 0.5, 1}};
    private static final double[][] TOP_SLAB = {{0, 0.5, 0, 1, 1, 1}};
    private static final double[][] FENCE_POST = {{0.375, 0, 0.375, 0.625, 1.5, 0.625}};
    /** East-facing stair, upright: a bottom slab plus the upper half of the east side. */
    private static final double[][] STAIR = {{0, 0, 0, 1, 0.5, 1}, {0.5, 0.5, 0, 1, 1, 1}};

    @Test
    @DisplayName("A full block covers all six faces")
    public void fullBlock() {
        assertEquals(0b111111, FaceCoverage.fullMask(FaceCoverage.fromBoxes(FULL)));
    }

    @Test
    @DisplayName("A bottom slab covers its bottom face and half of each side, but not its top")
    public void bottomSlab() {
        final long[][] f = FaceCoverage.fromBoxes(BOTTOM_SLAB);
        assertEquals(1 << 2, FaceCoverage.fullMask(f), "only the -Y face is covered completely");
        assertFalse(FaceCoverage.isFull(f[1]), "the +X side is only half covered");
        assertEquals(0L, f[3][0] | f[3][1] | f[3][2] | f[3][3], "the top face is not reached by the slab");
    }

    @Test
    @DisplayName("A bottom slab and a top slab side by side seal the boundary TOGETHER (vanilla: water does not pass)")
    public void slabsTogetherSeal() {
        final long[][] bottom = FaceCoverage.fromBoxes(BOTTOM_SLAB);
        final long[][] top = FaceCoverage.fromBoxes(TOP_SLAB);
        assertTrue(FaceCoverage.unionIsFull(bottom[1], top[0]), "bottom slab's +X face + top slab's -X face = whole face");
        assertFalse(FaceCoverage.unionIsFull(bottom[1], bottom[0]), "two bottom slabs leave the upper half open");
    }

    @Test
    @DisplayName("A stair seals against a block it interlocks with and leaks against a fence post")
    public void stairAndFence() {
        final long[][] stair = FaceCoverage.fromBoxes(STAIR);
        final long[][] fence = FaceCoverage.fromBoxes(FENCE_POST);
        assertTrue(FaceCoverage.isFull(stair[2]), "the stair's underside is a full face");
        assertTrue(FaceCoverage.isFull(stair[1]), "the stair's high side (+X) is a full face");
        assertFalse(FaceCoverage.isFull(stair[0]), "the open (step) side is not");
        assertFalse(FaceCoverage.unionIsFull(fence[1], fence[0]), "fence posts never seal a boundary");
        assertFalse(FaceCoverage.isFull(fence[2]));
    }

    @Test
    @DisplayName("A box that does not reach a face plane does not cover it")
    public void innerBoxCoversNothing() {
        final long[][] f = FaceCoverage.fromBoxes(new double[][]{{0.25, 0.25, 0.25, 0.75, 0.75, 0.75}});
        assertEquals(0, FaceCoverage.fullMask(f));
        for (int face = 0; face < 6; face++) {
            assertEquals(0L, f[face][0] | f[face][1] | f[face][2] | f[face][3]);
        }
    }
}

