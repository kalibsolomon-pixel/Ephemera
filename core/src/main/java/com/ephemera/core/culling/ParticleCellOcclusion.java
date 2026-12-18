package com.ephemera.core.culling;

/** Bounded dominant-axis DDA, proving a whole particle cell rather than sampling center rays. */
public final class ParticleCellOcclusion {
    private static final double EPSILON = 1.0e-7;
    /** L-infinity camera movement radius around the epoch anchor before invalidating cached proofs. */
    public static final double CAMERA_REUSE_RADIUS = 0.125;
    /** Conservative squared distance from the epoch anchor so no cached hit can ever cull within 3 blocks of live eye. */
    public static final double NEAR_ANCHOR_DIST_SQ = (3.0 + CAMERA_REUSE_RADIUS) * (3.0 + CAMERA_REUSE_RADIUS);
    /**
     * Conservative forward-depth bound strictly exceeding {@code 3.0 + CAMERA_REUSE_RADIUS + sqrt(3) * CAMERA_REUSE_RADIUS}
     * (~3.341506) so a unit-forward projection at or beyond this depth proves BOTH live-eye and anchor distance bounds.
     */
    public static final double SAFE_DEPTH_SKIP_THRESHOLD = 3.35;
    private final OpaqueLayerSweep.Solidity solidity;
    // Interleaved 4096-slot table: [slot*2] = packed cell key (26-bit x | 26-bit z | 12-bit y),
    // [slot*2 + 1] = packed (epoch << 1 | hidden) -> single L1/L2 cache line per probe at full capacity.
    private final long[] table = new long[4096 * 2];
    private long epoch = 1, frame = Long.MIN_VALUE, stamp;
    private long lastEpoch = -1L, lastKey;
    private boolean lastHidden;
    // Fixed epoch anchor (only updated when epoch bumps; never drifted on reuse frames).
    private double cameraX, cameraY, cameraZ;
    // Live eye position for the exact 3-block near-camera exemption.
    private double liveCamX, liveCamY, liveCamZ;
    private boolean anchorInitialized;
    private boolean cameraValid;
    private int frameProbeBudget = Integer.MAX_VALUE;
    private int frameProbesUsed;

    public ParticleCellOcclusion(OpaqueLayerSweep.Solidity solidity) {
        if (solidity == null) throw new IllegalArgumentException("solidity required");
        this.solidity = solidity;
    }

    /** Caps new world-reading cell probes per frame (0 or negative = unlimited); cache hits stay free. */
    public void setFrameProbeBudget(int maxProbesPerFrame) {
        this.frameProbeBudget = maxProbesPerFrame > 0 ? maxProbesPerFrame : Integer.MAX_VALUE;
    }

    /** Updates camera/terrain epoch once per frame so per-particle queries skip repeated camera checks. */
    public boolean prepareFrame(double cx, double cy, double cz, long frame, long terrainStamp) {
        if (!valid(cx) || !valid(cy) || !valid(cz)) {
            cameraValid = false;
            return false;
        }
        cameraValid = true;
        liveCamX = cx; liveCamY = cy; liveCamZ = cz;
        if (this.frame != frame) {
            this.frame = frame;
            this.frameProbesUsed = 0;
        }
        if (!anchorInitialized || stamp != terrainStamp
                || Math.abs(cx - cameraX) > CAMERA_REUSE_RADIUS
                || Math.abs(cy - cameraY) > CAMERA_REUSE_RADIUS
                || Math.abs(cz - cameraZ) > CAMERA_REUSE_RADIUS) {
            anchorInitialized = true;
            stamp = terrainStamp; cameraX = cx; cameraY = cy; cameraZ = cz;
            epoch++;
            lastEpoch = -1L;
        }
        return true;
    }

    /** Fast per-particle probe after {@link #prepareFrame}; caller already verified finite coordinates. */
    public boolean isOccludedFast(double x, double y, double z, double radius) {
        return isOccludedFast(x, y, z, radius, Double.NaN);
    }

    /**
     * Fast per-particle probe accepting an optional unit-forward camera depth; when
     * {@code forwardDepth >= SAFE_DEPTH_SKIP_THRESHOLD}, both 3D near-eye distance checks are
     * mathematically guaranteed to pass and can be skipped. Pass {@code Double.NaN} if unavailable.
     */
    public boolean isOccludedFast(double x, double y, double z, double radius, double forwardDepth) {
        if (!cameraValid || !(radius >= 0 && radius <= .5)
                || Math.abs(x) >= 30_000_064 || Math.abs(y) >= 2048 || Math.abs(z) >= 30_000_064) return false;
        double cx = cameraX, cy = cameraY, cz = cameraZ;
        if (!(forwardDepth >= SAFE_DEPTH_SKIP_THRESHOLD)) {
            double ldx = x - liveCamX, ldy = y - liveCamY, ldz = z - liveCamZ;
            if (ldx * ldx + ldy * ldy + ldz * ldz < 9.0) return false;
            double dx = x - cx, dy = y - cy, dz = z - cz;
            if (dx * dx + dy * dy + dz * dz < NEAR_ANCHOR_DIST_SQ) return false;
        }
        int bx = fastFloor(x), by = fastFloor(y), bz = fastFloor(z);
        long key = packCellKey(bx, by, bz);
        if (lastEpoch == epoch && lastKey == key) {
            return lastHidden;
        }
        int slot = ((bx * 73428767 ^ by * 912931 ^ bz * 438289) & 4095) << 1;
        long st = table[slot + 1];
        if ((st >>> 1) == epoch && table[slot] == key) {
            boolean h = (st & 1L) != 0L;
            lastEpoch = epoch; lastKey = key; lastHidden = h;
            return h;
        }
        if (frameProbesUsed >= frameProbeBudget) {
            // Fail open without polluting the cell cache when per-frame probe budget is exhausted.
            return false;
        }
        frameProbesUsed++;
        double ax = Math.abs(bx + .5 - cx), ay = Math.abs(by + .5 - cy), az = Math.abs(bz + .5 - cz);
        boolean result;
        if (ax >= ay && ax >= az) result = probe(0, cx, cy, cz, bx, by, bz);
        else if (ay >= az) result = probe(1, cy, cx, cz, by, bx, bz);
        else result = probe(2, cz, cx, cy, bz, bx, by);
        table[slot] = key;
        table[slot + 1] = (epoch << 1) | (result ? 1L : 0L);
        lastEpoch = epoch; lastKey = key; lastHidden = result;
        return result;
    }

    /**
     * Fast per-particle probe with a caller-owned 2-long cache ({@code prevKey}, {@code prevState}).
     * Returns bit 0 = occluded, bit 1 = caller should write back ({@link #lastResolvedKey()},
     * {@link #lastResolvedState()}) to the particle. Budget-exhausted fail-open and near-eye/invalid
     * exits always return {@code 0} without polluting either the cell table or the particle cache.
     */
    public int queryFastWithCache(double x, double y, double z, double radius, double forwardDepth,
                                  long prevKey, long prevState) {
        if (!cameraValid || !(radius >= 0 && radius <= .5)
                || Math.abs(x) >= 30_000_064 || Math.abs(y) >= 2048 || Math.abs(z) >= 30_000_064) return 0;
        double cx = cameraX, cy = cameraY, cz = cameraZ;
        if (!(forwardDepth >= SAFE_DEPTH_SKIP_THRESHOLD)) {
            double ldx = x - liveCamX, ldy = y - liveCamY, ldz = z - liveCamZ;
            if (ldx * ldx + ldy * ldy + ldz * ldz < 9.0) return 0;
            double dx = x - cx, dy = y - cy, dz = z - cz;
            if (dx * dx + dy * dy + dz * dz < NEAR_ANCHOR_DIST_SQ) return 0;
        }
        int bx = fastFloor(x), by = fastFloor(y), bz = fastFloor(z);
        long key = packCellKey(bx, by, bz);
        long ep = epoch;
        if ((prevState >>> 1) == ep && prevKey == key) {
            return (int) (prevState & 1L);
        }
        if (lastEpoch == ep && lastKey == key) {
            return lastHidden ? 3 : 2;
        }
        int slot = ((bx * 73428767 ^ by * 912931 ^ bz * 438289) & 4095) << 1;
        long st = table[slot + 1];
        if ((st >>> 1) == ep && table[slot] == key) {
            boolean h = (st & 1L) != 0L;
            lastEpoch = ep; lastKey = key; lastHidden = h;
            return h ? 3 : 2;
        }
        if (frameProbesUsed >= frameProbeBudget) {
            return 0;
        }
        frameProbesUsed++;
        double ax = Math.abs(bx + .5 - cx), ay = Math.abs(by + .5 - cy), az = Math.abs(bz + .5 - cz);
        boolean result;
        if (ax >= ay && ax >= az) result = probe(0, cx, cy, cz, bx, by, bz);
        else if (ay >= az) result = probe(1, cy, cx, cz, by, bx, bz);
        else result = probe(2, cz, cx, cy, bz, bx, by);
        table[slot] = key;
        table[slot + 1] = (ep << 1) | (result ? 1L : 0L);
        lastEpoch = ep; lastKey = key; lastHidden = result;
        return result ? 3 : 2;
    }

    /**
     * Direct cell probe for callers that have already validated camera/terrain state, coordinate
     * bounds, distance bounds, and missed the per-particle cache. Returns bit 0 = occluded,
     * bit 1 = resolved (caller may write back {@link #lastResolvedKey()}/{@link #lastResolvedState()}).
     * Budget-exhausted fail-open returns {@code 0} without polluting cache state.
     */
    public int queryPrecheckedCell(int bx, int by, int bz, long key) {
        if (!cameraValid) return 0;
        long ep = epoch;
        if (lastEpoch == ep && lastKey == key) {
            return lastHidden ? 3 : 2;
        }
        int slot = ((bx * 73428767 ^ by * 912931 ^ bz * 438289) & 4095) << 1;
        long st = table[slot + 1];
        if ((st >>> 1) == ep && table[slot] == key) {
            boolean h = (st & 1L) != 0L;
            lastEpoch = ep; lastKey = key; lastHidden = h;
            return h ? 3 : 2;
        }
        if (frameProbesUsed >= frameProbeBudget) {
            return 0;
        }
        frameProbesUsed++;
        double cx = cameraX, cy = cameraY, cz = cameraZ;
        double ax = Math.abs(bx + .5 - cx), ay = Math.abs(by + .5 - cy), az = Math.abs(bz + .5 - cz);
        boolean result;
        if (ax >= ay && ax >= az) result = probe(0, cx, cy, cz, bx, by, bz);
        else if (ay >= az) result = probe(1, cy, cx, cz, by, bx, bz);
        else result = probe(2, cz, cx, cy, bz, bx, by);
        table[slot] = key;
        table[slot + 1] = (ep << 1) | (result ? 1L : 0L);
        lastEpoch = ep; lastKey = key; lastHidden = result;
        return result ? 3 : 2;
    }

    public static long packCellKey(int bx, int by, int bz) {
        return (((long) bx & 0x3FFFFFFL) << 38) | (((long) bz & 0x3FFFFFFL) << 12) | ((long) by & 0xFFFL);
    }

    public long currentEpoch() {
        return epoch;
    }

    public double anchorX() {
        return cameraX;
    }

    public double anchorY() {
        return cameraY;
    }

    public double anchorZ() {
        return cameraZ;
    }

    public boolean isCameraValid() {
        return cameraValid;
    }

    public long currentTerrainStamp() {
        return stamp;
    }

    public long lastResolvedKey() {
        return lastKey;
    }

    public long lastResolvedState() {
        return (lastEpoch << 1) | (lastHidden ? 1L : 0L);
    }

    private static int fastFloor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }

    public boolean isOccluded(double cx, double cy, double cz, double x, double y, double z,
                              double radius, long frame, long terrainStamp) {
        if (!prepareFrame(cx, cy, cz, frame, terrainStamp)
                || !Double.isFinite(x + y + z + radius)) return false;
        return isOccludedFast(x, y, z, radius);
    }

    private static boolean valid(double value) { return Double.isFinite(value) && Math.abs(value) < 30_000_064; }

    private boolean probe(int axis, double c, double ca, double cb, int target, int a, int b) {
        // Three monomorphic probes: the axis dispatch is resolved once here and each probe keeps
        // the solidity-coordinate placement fixed, with no per-cell switch inside the loops.
        return switch (axis) {
            case 0 -> probeDominant(c, ca, cb, target, a, b);
            case 1 -> probeDominantY(c, ca, cb, target, a, b);
            default -> probeDominantZ(c, ca, cb, target, a, b);
        };
    }

    /** X-dominant probe over the anchor-centered camera box {@code [c-R, c+R] x [ca-R, ca+R] x [cb-R, cb+R]}. */
    private boolean probeDominant(double c, double ca, double cb, int target, int a, int b) {
        double cMin = c - CAMERA_REUSE_RADIUS, cMax = c + CAMERA_REUSE_RADIUS;
        double t0 = target - .75, t1 = target + 1.75;
        if (!(cMax < t0 || cMin > t1)) return false;
        int step = cMax < t0 ? -1 : 1;
        int layer = step < 0 ? (int) Math.ceil(t0) - 2 : (int) Math.floor(t1) + 1;
        double caLo = ca - CAMERA_REUSE_RADIUS, caHi = ca + CAMERA_REUSE_RADIUS;
        double cbLo = cb - CAMERA_REUSE_RADIUS, cbHi = cb + CAMERA_REUSE_RADIUS;
        double aLo = a - .75, aHi = a + 1.75;
        double bLo = b - .75, bHi = b + 1.75;
        for (int n = 0; n < 16; n++, layer += step) {
            // A complete solid slab must lie strictly between the entire camera box and target box.
            if (!(cMax < layer && layer + 1 < t0 || t1 < layer && layer + 1 < cMin)) break;
            double p = layer + .5;
            double u = (p - cMin) / (t0 - cMin), v = (p - cMax) / (t1 - cMax);
            int a0 = fastFloor(Math.min(caLo + (aLo - caLo) * u, caLo + (aLo - caLo) * v) - EPSILON);
            int a1 = fastFloor(Math.max(caHi + (aHi - caHi) * u, caHi + (aHi - caHi) * v) + EPSILON);
            int b0 = fastFloor(Math.min(cbLo + (bLo - cbLo) * u, cbLo + (bLo - cbLo) * v) - EPSILON);
            int b1 = fastFloor(Math.max(cbHi + (bHi - cbHi) * u, cbHi + (bHi - cbHi) * v) + EPSILON);
            if (a1 - a0 > 3 || b1 - b0 > 3) continue; // <= 16 cells/step, <= 256 total.
            boolean full = true;
            outer: for (int ia = a0; ia <= a1; ia++) for (int ib = b0; ib <= b1; ib++) {
                if (!solidity.isOpaque(layer, ia, ib)) { full = false; break outer; }
            }
            if (full) return true;
        }
        return false;
    }

    /** Y-dominant probe over the anchor-centered camera box. */
    private boolean probeDominantY(double c, double ca, double cb, int target, int a, int b) {
        double cMin = c - CAMERA_REUSE_RADIUS, cMax = c + CAMERA_REUSE_RADIUS;
        double t0 = target - .75, t1 = target + 1.75;
        if (!(cMax < t0 || cMin > t1)) return false;
        int step = cMax < t0 ? -1 : 1;
        int layer = step < 0 ? (int) Math.ceil(t0) - 2 : (int) Math.floor(t1) + 1;
        double caLo = ca - CAMERA_REUSE_RADIUS, caHi = ca + CAMERA_REUSE_RADIUS;
        double cbLo = cb - CAMERA_REUSE_RADIUS, cbHi = cb + CAMERA_REUSE_RADIUS;
        double aLo = a - .75, aHi = a + 1.75;
        double bLo = b - .75, bHi = b + 1.75;
        for (int n = 0; n < 16; n++, layer += step) {
            if (!(cMax < layer && layer + 1 < t0 || t1 < layer && layer + 1 < cMin)) break;
            double p = layer + .5;
            double u = (p - cMin) / (t0 - cMin), v = (p - cMax) / (t1 - cMax);
            int a0 = fastFloor(Math.min(caLo + (aLo - caLo) * u, caLo + (aLo - caLo) * v) - EPSILON);
            int a1 = fastFloor(Math.max(caHi + (aHi - caHi) * u, caHi + (aHi - caHi) * v) + EPSILON);
            int b0 = fastFloor(Math.min(cbLo + (bLo - cbLo) * u, cbLo + (bLo - cbLo) * v) - EPSILON);
            int b1 = fastFloor(Math.max(cbHi + (bHi - cbHi) * u, cbHi + (bHi - cbHi) * v) + EPSILON);
            if (a1 - a0 > 3 || b1 - b0 > 3) continue;
            boolean full = true;
            outer: for (int ia = a0; ia <= a1; ia++) for (int ib = b0; ib <= b1; ib++) {
                if (!solidity.isOpaque(ia, layer, ib)) { full = false; break outer; }
            }
            if (full) return true;
        }
        return false;
    }

    /** Z-dominant probe over the anchor-centered camera box. */
    private boolean probeDominantZ(double c, double ca, double cb, int target, int a, int b) {
        double cMin = c - CAMERA_REUSE_RADIUS, cMax = c + CAMERA_REUSE_RADIUS;
        double t0 = target - .75, t1 = target + 1.75;
        if (!(cMax < t0 || cMin > t1)) return false;
        int step = cMax < t0 ? -1 : 1;
        int layer = step < 0 ? (int) Math.ceil(t0) - 2 : (int) Math.floor(t1) + 1;
        double caLo = ca - CAMERA_REUSE_RADIUS, caHi = ca + CAMERA_REUSE_RADIUS;
        double cbLo = cb - CAMERA_REUSE_RADIUS, cbHi = cb + CAMERA_REUSE_RADIUS;
        double aLo = a - .75, aHi = a + 1.75;
        double bLo = b - .75, bHi = b + 1.75;
        for (int n = 0; n < 16; n++, layer += step) {
            if (!(cMax < layer && layer + 1 < t0 || t1 < layer && layer + 1 < cMin)) break;
            double p = layer + .5;
            double u = (p - cMin) / (t0 - cMin), v = (p - cMax) / (t1 - cMax);
            int a0 = fastFloor(Math.min(caLo + (aLo - caLo) * u, caLo + (aLo - caLo) * v) - EPSILON);
            int a1 = fastFloor(Math.max(caHi + (aHi - caHi) * u, caHi + (aHi - caHi) * v) + EPSILON);
            int b0 = fastFloor(Math.min(cbLo + (bLo - cbLo) * u, cbLo + (bLo - cbLo) * v) - EPSILON);
            int b1 = fastFloor(Math.max(cbHi + (bHi - cbHi) * u, cbHi + (bHi - cbHi) * v) + EPSILON);
            if (a1 - a0 > 3 || b1 - b0 > 3) continue;
            boolean full = true;
            outer: for (int ia = a0; ia <= a1; ia++) for (int ib = b0; ib <= b1; ib++) {
                if (!solidity.isOpaque(ia, ib, layer)) { full = false; break outer; }
            }
            if (full) return true;
        }
        return false;
    }
}
