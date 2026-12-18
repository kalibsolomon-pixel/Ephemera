package com.ephemera.core.culling;

import java.util.Random;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ParticleCellOcclusionTest {
    private static boolean arena(int x, int y, int z) {
        return y == 129 || z == 10 && x >= -10 && x <= 10 && y >= 130 && y <= 136;
    }

    @Test void closeParticlesDoNotReadWorld() {
        ParticleCellOcclusion p = new ParticleCellOcclusion((x, y, z) -> { fail("close particle world read"); return true; });
        assertFalse(p.isOccluded(.5, 131.6, .5, .5, 131.6, 3.49, .2, 1, 1));
    }

    @Test void hiddenParticlesUseFewReadsThenAnEntireCellReusesTheProof() {
        int[] reads = {0};
        ParticleCellOcclusion p = new ParticleCellOcclusion((x, y, z) -> { reads[0]++; return arena(x, y, z); });
        assertTrue(p.isOccluded(.5, 131.6, .5, .5, 130.5, 12.5, .2, 1, 1));
        assertTrue(reads[0] <= 16, "wall next to target should take just one layer");
        int initial = reads[0];
        for (int i = 0; i < 200; i++) {
            double fraction = i / 200.0;
            assertTrue(p.isOccluded(.5, 131.6, .5, fraction, 130 + fraction, 12 + fraction,
                    fraction * .5, 1, 1));
        }
        assertEquals(initial, reads[0], "moving centers and radii in the cell must need zero further reads");
    }

    @Test void particlesAtDifferentWallHeightsAreHidden() {
        ParticleCellOcclusion p = new ParticleCellOcclusion(ParticleCellOcclusionTest::arena);
        for (double y : new double[] {130.5, 132.5, 134.5}) {
            assertTrue(p.isOccluded(.5, 131.6, .5, .5, y, 12.5, .2, 1, 1), "y=" + y);
        }
    }

    @Test void frontParticlesAndParticlesPeekingPastSideOrTopStayVisible() {
        ParticleCellOcclusion p = new ParticleCellOcclusion(ParticleCellOcclusionTest::arena);
        assertFalse(p.isOccluded(.5, 131.6, .5, .5, 132.5, 8.5, .2, 1, 1));
        // Quad reaches .1 past the edge; its center ray alone is blocked.
        assertFalse(p.isOccluded(11.1, 131.6, .5, 10.9, 132.5, 12.5, .2, 2, 1));
        assertFalse(p.isOccluded(.5, 137.2, .5, .5, 136.9, 12.5, .2, 3, 1));
    }

    @Test void frameTerrainAndCameraChangesInvalidateResults() {
        boolean[] wall = {true};
        int[] reads = {0};
        ParticleCellOcclusion p = new ParticleCellOcclusion((x, y, z) -> { reads[0]++; return wall[0] && arena(x, y, z); });
        assertTrue(p.isOccluded(.5, 131.6, .5, .5, 130.5, 12.5, .2, 1, 1));
        int afterFirst = reads[0];
        // Same terrainStamp and exact camera across frames reuses the cell proof with zero reads.
        assertTrue(p.isOccluded(.5, 131.6, .5, .5, 130.5, 12.5, .2, 2, 1));
        assertEquals(afterFirst, reads[0]);
        // Small camera moves within CAMERA_REUSE_RADIUS (0.125 L-inf) around the anchor reuse with zero reads.
        assertTrue(p.isOccluded(.58, 131.68, .42, .5, 130.5, 12.5, .2, 3, 1));
        assertEquals(afterFirst, reads[0], "camera inside anchor reuse box must need zero further reads");
        // Wall removal while camera is STILL inside the reuse box must immediately invalidate via terrainStamp.
        wall[0] = false;
        assertFalse(p.isOccluded(.58, 131.68, .42, .5, 130.5, 12.5, .2, 3, 2));
        wall[0] = true;
        assertTrue(p.isOccluded(.5, 131.6, .5, .5, 130.5, 12.5, .2, 4, 3));
        int beforeDrift = reads[0];
        // Cumulative steps staying <= 0.125 from anchor (.5) reuse; crossing 0.125 must invalidate (no anchor drift).
        assertTrue(p.isOccluded(.60, 131.6, .5, .5, 130.5, 12.5, .2, 5, 3));
        assertEquals(beforeDrift, reads[0]);
        assertTrue(p.isOccluded(.63, 131.6, .5, .5, 130.5, 12.5, .2, 6, 3));
        assertTrue(reads[0] > beforeDrift, "crossing CAMERA_REUSE_RADIUS from fixed anchor must invalidate");
        assertFalse(p.isOccluded(20.5, 131.6, .5, .5, 130.5, 12.5, .2, 6, 3));
    }

    @Test void doorwayEdgeNeverFalselyCullsWithinAnchorCameraBox() {
        // 1-block doorway right in front of the camera: anchor at x=0.5, wall at z=2 with gap at x=1.
        // Moving the live eye by +0.125 shifts rays toward x=1, so the camera-box proof must fail open.
        ParticleCellOcclusion p = new ParticleCellOcclusion((x, y, z) -> z == 2 && x != 1);
        assertFalse(p.isOccluded(0.95, 0.5, 0.5, 1.0, 0.5, 8.5, 0.2, 1, 1));
        assertFalse(p.isOccluded(1.05, 0.5, 0.5, 1.0, 0.5, 8.5, 0.2, 2, 1));
    }

    @Test void collisionsOnlyEvictAndVisibleResultsAreCachedToo() {
        int[] reads = {0};
        ParticleCellOcclusion p = new ParticleCellOcclusion((x, y, z) -> { reads[0]++; return arena(x, y, z); });
        assertTrue(p.isOccluded(.5, 131.6, .5, .5, 130.5, 12.5, .2, 1, 1));
        assertFalse(p.isOccluded(.5, 131.6, .5, 4096.5, 130.5, 12.5, .2, 1, 1));
        int after = reads[0];
        assertFalse(p.isOccluded(.5, 131.6, .5, 4096.8, 130.8, 12.8, .5, 1, 1));
        assertEquals(after, reads[0]);
        assertTrue(p.isOccluded(.5, 131.6, .5, .5, 130.5, 12.5, .2, 1, 1));
        assertTrue(reads[0] > after);
    }

    @Test void reverseNegativeCoordinatesAndEveryAxisWork() {
        assertTrue(new ParticleCellOcclusion((x, y, z) -> x == 10).isOccluded(
                .5, .5, .5, 12.5, .5, .5, .2, 1, 1));
        assertTrue(new ParticleCellOcclusion((x, y, z) -> x == -10).isOccluded(
                .5, .5, .5, -12.5, .5, .5, .2, 1, 1));
        assertTrue(new ParticleCellOcclusion((x, y, z) -> y == 10).isOccluded(
                .5, .5, .5, .5, 12.5, .5, .2, 1, 1));
        assertTrue(new ParticleCellOcclusion((x, y, z) -> y == -10).isOccluded(
                .5, .5, .5, .5, -12.5, .5, .2, 1, 1));
        assertTrue(new ParticleCellOcclusion((x, y, z) -> z == 10).isOccluded(
                .5, .5, .5, .5, .5, 12.5, .2, 1, 1));
        assertTrue(new ParticleCellOcclusion((x, y, z) -> z == -10).isOccluded(
                .5, .5, .5, .5, .5, -12.5, .2, 1, 1));
    }

    @Test void worldReadsAreBoundedAndUnknownAirFailsOpen() {
        int[] reads = {0};
        ParticleCellOcclusion p = new ParticleCellOcclusion((x, y, z) -> { reads[0]++; return false; });
        assertFalse(p.isOccluded(.5, .5, .5, .5, .5, 1000.5, .5, 1, 1));
        assertTrue(reads[0] > 0 && reads[0] <= 16, "an empty 1000-block ray still visits at most 16 cells");
        reads[0] = 0;
        ParticleCellOcclusion partial = new ParticleCellOcclusion((x, y, z) -> { reads[0]++; return x != 1 || y != 1; });
        partial.isOccluded(.5, .5, .5, .5, .5, 1000.5, .5, 1, 1);
        assertTrue(reads[0] <= 256);
    }

    @Test void unsupportedSizesAndInvalidInputsDoNotReadWorld() {
        ParticleCellOcclusion p = new ParticleCellOcclusion((x, y, z) -> { fail("invalid input world read"); return true; });
        for (double radius : new double[] {-.1, .5001, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertFalse(p.isOccluded(.5, .5, .5, .5, .5, 12.5, radius, 1, 1));
        }
        assertFalse(p.isOccluded(.5, .5, .5, Double.NaN, .5, 12.5, .2, 1, 1));
        assertFalse(p.isOccluded(Double.NaN, .5, .5, .5, .5, 12.5, .2, 1, 1));
        assertFalse(p.isOccluded(.5, .5, .5, .5, 30_000_064, 12.5, .2, 1, 1));
    }

    @Test void randomizedOpenRaysThroughPunchedWallsNeverCull() {
        Random random = new Random(0x262E9FEL);
        double r = ParticleCellOcclusion.CAMERA_REUSE_RADIUS;
        for (int i = 0; i < 2000; i++) {
            double ax = random.nextDouble() * 8 - 4, ay = random.nextDouble() * 8 - 4;
            double az = 0.0;
            // Live eye anywhere inside [-R, +R]^3 around the cached anchor.
            double cx = ax + (random.nextDouble() * 2 - 1) * r;
            double cy = ay + (random.nextDouble() * 2 - 1) * r;
            double cz = az + (random.nextDouble() * 2 - 1) * r;
            double x = random.nextDouble() * 8 - 4, y = random.nextDouble() * 8 - 4;
            double z = 12 + random.nextDouble() * 10, radius = random.nextDouble() * .5;
            // Punch a hole on an actual ray from the live eye to a point INSIDE the rendered sphere.
            double ex = x + radius * .5, ey = y - radius * .5;
            double xa = cx + (ex - cx) * ((10 - cz) / (z - cz)), xb = cx + (ex - cx) * ((11 - cz) / (z - cz));
            double ya = cy + (ey - cy) * ((10 - cz) / (z - cz)), yb = cy + (ey - cy) * ((11 - cz) / (z - cz));
            int hx0 = (int) Math.floor(Math.min(xa, xb)), hx1 = (int) Math.floor(Math.max(xa, xb));
            int hy0 = (int) Math.floor(Math.min(ya, yb)), hy1 = (int) Math.floor(Math.max(ya, yb));
            ParticleCellOcclusion p = new ParticleCellOcclusion((bx, by, bz) -> bz == 10
                    && !(bx >= hx0 && bx <= hx1 && by >= hy0 && by <= hy1));
            // Seed anchor at (ax, ay, az), then verify live eye (cx, cy, cz) reuses and never falsely culls.
            assertFalse(p.isOccluded(ax, ay, az, x, y, z, radius, 1, 1), "anchor case " + i);
            assertFalse(p.isOccluded(cx, cy, cz, x, y, z, radius, 2, 1), "live-eye reuse case " + i);
        }
    }

    @Test void frameProbeBudgetFailsOpenWithoutPollutingCache() {
        int[] reads = {0};
        ParticleCellOcclusion p = new ParticleCellOcclusion((x, y, z) -> { reads[0]++; return arena(x, y, z); });
        p.setFrameProbeBudget(1);
        // First distinct hidden cell consumes the 1-probe budget and caches occluded
        assertTrue(p.isOccluded(.5, 131.6, .5, .5, 130.5, 12.5, .2, 1, 1));
        int afterFirst = reads[0];
        // Second distinct hidden cell exceeds frame 1 budget -> fails open with zero world reads
        assertFalse(p.isOccluded(.5, 131.6, .5, 2.5, 130.5, 12.5, .2, 1, 1));
        assertEquals(afterFirst, reads[0]);
        // On frame 2 (budget resets), the second cell was NOT polluted as visible and now proves occluded!
        assertTrue(p.isOccluded(.5, 131.6, .5, 2.5, 130.5, 12.5, .2, 2, 1));
        assertTrue(reads[0] > afterFirst);
    }

    @Test void depthShortcutRespectsAnchorTriangleInequality() {
        // Counterexample: anchor at (0,0,0), live eye at (+R,+R,+R), unit forward = (-1,-1,-1)/sqrt(3).
        // A particle at depth = 3.125 along fwd from live eye has |x - anchor| = 3.125 - sqrt(3)*0.125 = 2.9085 < 3.125.
        int[] reads = {0};
        ParticleCellOcclusion p = new ParticleCellOcclusion((x, y, z) -> { reads[0]++; return true; });
        double r = ParticleCellOcclusion.CAMERA_REUSE_RADIUS;
        assertTrue(p.prepareFrame(0.0, 0.0, 0.0, 1, 1));
        assertTrue(p.prepareFrame(r, r, r, 2, 1));
        double invSqrt3 = 1.0 / Math.sqrt(3.0);
        double depth = 3.125;
        double px = r - depth * invSqrt3;
        double py = r - depth * invSqrt3;
        double pz = r - depth * invSqrt3;
        assertFalse(p.isOccludedFast(px, py, pz, 0.2, depth),
                "depth=3.125 must NOT skip anchor distance check when live eye is offset by (+R,+R,+R)");
        assertEquals(0, reads[0], "near-anchor particle must fail open without reading world");

        ParticleCellOcclusion wall = new ParticleCellOcclusion((x, y, z) -> z == 2);
        assertTrue(wall.prepareFrame(0.5, 0.5, 0.5, 1, 1));
        assertTrue(wall.isOccludedFast(0.5, 0.5, 6.5, 0.2, 6.0));
    }

    @Test void perParticleCacheHitsWithoutReadsAndRespectsRadiusBudgetAndEpoch() {
        int[] reads = {0};
        ParticleCellOcclusion p = new ParticleCellOcclusion((x, y, z) -> { reads[0]++; return arena(x, y, z); });
        p.setFrameProbeBudget(1);
        assertTrue(p.prepareFrame(.5, 131.6, .5, 1, 1));

        // First query resolves hidden cell and requests writeback (bit 1 set, bit 0 = occluded).
        int r1 = p.queryFastWithCache(.5, 130.5, 12.5, .2, 12.0, 0L, 0L);
        assertEquals(3, r1);
        long key1 = p.lastResolvedKey(), st1 = p.lastResolvedState();
        int afterFirst = reads[0];
        assertTrue(afterFirst > 0);

        // Same cell + same epoch hits per-particle cache directly (returns 1 = occluded, no writeback, zero reads).
        assertEquals(1, p.queryFastWithCache(.6, 130.6, 12.6, .2, 12.1, key1, st1));
        assertEquals(afterFirst, reads[0]);

        // Dynamic radius growth > 0.5 MUST fail open (return 0) even with cached occluded key/state!
        assertEquals(0, p.queryFastWithCache(.6, 130.6, 12.6, .6, 12.1, key1, st1));

        // Second distinct cell exceeds frame 1 budget -> fails open (0, NO writeback so particle cache stays unpolluted).
        assertEquals(0, p.queryFastWithCache(2.5, 130.5, 12.5, .2, 12.0, 0L, 0L));
        assertEquals(afterFirst, reads[0]);

        // Terrain stamp bump increments epoch -> old per-particle cache misses and re-probes.
        assertTrue(p.prepareFrame(.5, 131.6, .5, 2, 2));
        int r2 = p.queryFastWithCache(.5, 130.5, 12.5, .2, 12.0, key1, st1);
        assertEquals(3, r2);
        assertTrue(reads[0] > afterFirst);
    }

    @Test
    void queryPrecheckedCellMatchesCachedProbeAndRespectsBudget() {
        int[] reads = {0};
        ParticleCellOcclusion p = new ParticleCellOcclusion((x, y, z) -> {
            reads[0]++;
            return z == 5 && Math.abs(x) <= 20 && Math.abs(y - 130) <= 20;
        });
        p.setFrameProbeBudget(1);
        assertTrue(p.prepareFrame(.5, 131.6, .5, 1, 1));
        long key1 = ParticleCellOcclusion.packCellKey(0, 130, 12);
        // First cell probes behind solid wall z == 5 -> returns 3 (occluded + resolved).
        assertEquals(3, p.queryPrecheckedCell(0, 130, 12, key1));
        int afterFirst = reads[0];
        assertTrue(afterFirst > 0);
        // Repeat hit uses MRU with zero additional world reads.
        assertEquals(3, p.queryPrecheckedCell(0, 130, 12, key1));
        assertEquals(afterFirst, reads[0]);
        // Second cell exceeds frame probe budget -> fails open (0, no resolved bit, zero reads).
        long key2 = ParticleCellOcclusion.packCellKey(2, 130, 12);
        assertEquals(0, p.queryPrecheckedCell(2, 130, 12, key2));
        assertEquals(afterFirst, reads[0]);
    }
}
