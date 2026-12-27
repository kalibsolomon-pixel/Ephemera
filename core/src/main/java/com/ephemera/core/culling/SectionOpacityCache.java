package com.ephemera.core.culling;

import java.util.Arrays;

/**
 * 256 two-way sets of exact section keys and lazy opacity bitsets persisted across frames while the
 * stamp is unchanged. MC-free; the world reads live behind {@link Loader} (mirrors
 * {@link ParticleCellOcclusion}'s solidity seam) so the bookkeeping is unit-testable.
 *
 * <p>Validity is tracked per 64-cell <em>word</em>. A recycled or invalidated slot leaves the
 * previous section's word bytes in place but marks every word invalid, and the first probe of
 * each word clears both word arrays before validating the probed bit — stale bits from a
 * recycled section can never read as known/opaque. The word check lives inside the
 * section-match branch: probing a second word of the same section costs one word clear, never
 * a slot wipe, so a slot holds all 64 words of its section at once.
 */
public final class SectionOpacityCache<C, S> {
	/** World seam: load one section and evaluate cell opacity against it. */
	public interface Loader<C, S> {
		/** Loads the live section containing cell (x, y, z), or null when unloaded. */
		S load(C context, int sx, int sy, int sz, int x, int y, int z);

		/** True when the section is absent or entirely air (every cell known not-opaque). */
		boolean missingOrAir(C context, S section);

		/** Exact opacity predicate for one cell; must fail open (false) for transparent/dynamic states. */
		boolean isOpaque(C context, S section, int x, int y, int z);
	}

	private static final int SETS = 256;
	private static final int SLOTS = SETS * 2;
	private static final int MASK = SETS - 1;
	private final boolean[] evictSecond = new boolean[SETS];
	// Reject unrelated chunk unloads without scanning the slots. Hash collisions only
	// cause extra scans. Exact coordinates still decide which entries are invalidated.
	private final int[] columnCounts = new int[1024];

	private final Loader<C, S> loader;
	private final S[] sections = (S[]) new Object[SLOTS];
	private final int[] xs = new int[SLOTS], ys = new int[SLOTS], zs = new int[SLOTS];
	private final long[] stamps = new long[SLOTS];
	private final long[] sectionFrames = new long[SLOTS];
	private final long[][] known = new long[SLOTS][64], opaque = new long[SLOTS][64];
	// Per-slot 64-bit validity mask over the known/opaque words (wave 6).
	private final long[] knownWordMasks = new long[SLOTS];
	private boolean hasSectionRefs;

	public SectionOpacityCache(Loader<C, S> loader) {
		if (loader == null) throw new IllegalArgumentException("loader required");
		this.loader = loader;
	}

	/** Releases section references at frame end without discarding valid opacity bitsets. */
	public void releaseSections() {
		if (!hasSectionRefs) {
			return;
		}
		hasSectionRefs = false;
		Arrays.fill(sections, null);
		Arrays.fill(sectionFrames, 0L);
	}

	/** Full invalidation on terrain revision or world change. */
	public void clear() {
		hasSectionRefs = false;
		Arrays.fill(sections, null);
		Arrays.fill(sectionFrames, 0L);
		Arrays.fill(stamps, 0L);
		Arrays.fill(columnCounts, 0);
	}

	private static int column(int sx, int sz) {
		return (sx * 31 + sz) & 1023;
	}

	private boolean matches(int i, int sx, int sy, int sz) {
		return stamps[i] != 0L && xs[i] == sx && ys[i] == sy && zs[i] == sz;
	}

	private void invalidate(int i) {
		columnCounts[column(xs[i], zs[i])]--;
		stamps[i] = 0L;
		sectionFrames[i] = 0L;
		sections[i] = null;
		knownWordMasks[i] = 0L;
	}

	/** Targeted invalidation of one 16x16x16 section after a block opacity change. */
	public void invalidateSection(int sx, int sy, int sz) {
		int h = sx * 0x9E3779B1 ^ sy * 0x85EBCA77 ^ sz * 0xC2B2AE3D;
		int slot = (h ^ (h >>> 16)) & MASK;
		if (matches(slot, sx, sy, sz)) invalidate(slot);
		else if (matches(slot + SETS, sx, sy, sz)) invalidate(slot + SETS);
	}

	/** Targeted invalidation of one chunk column after chunk load or unload. */
	public void invalidateColumn(int sx, int sz) {
		if (columnCounts[column(sx, sz)] == 0) return;
		for (int i = 0; i < SLOTS; i++) {
			if (stamps[i] != 0L && xs[i] == sx && zs[i] == sz) {
				invalidate(i);
			}
		}
	}

	public boolean isOpaque(C context, long stamp, long frame, int x, int y, int z) {
		int sx = x >> 4, sy = y >> 4, sz = z >> 4;
		if (stamp == 0L) {
			S section = loader.load(context, sx, sy, sz, x, y, z);
			return !loader.missingOrAir(context, section) && loader.isOpaque(context, section, x, y, z);
		}
		int h = sx * 0x9E3779B1 ^ sy * 0x85EBCA77 ^ sz * 0xC2B2AE3D;
		int slot = (h ^ (h >>> 16)) & MASK;
		int cell = (y & 15) << 8 | (z & 15) << 4 | (x & 15);
		int word = cell >>> 6;
		long bit = 1L << cell;
		if (!matches(slot, sx, sy, sz)) {
			int second = slot + SETS;
			if (matches(second, sx, sy, sz)) {
				slot = second;
			} else if (stamps[slot] != 0L) {
				if (stamps[second] == 0L) {
					slot = second;
				} else {
					int set = slot;
					if (evictSecond[set]) slot = second;
					evictSecond[set] = !evictSecond[set];
					invalidate(slot);
				}
			}
		}
		if (stamps[slot] != stamp) {
			if (stamps[slot] == 0L) columnCounts[column(sx, sz)]++;
			xs[slot] = sx;
			ys[slot] = sy;
			zs[slot] = sz;
			stamps[slot] = stamp;
			sectionFrames[slot] = 0L;
			sections[slot] = null;
			// Recycled slot: every word holds the previous section's data. Leave the stale bytes
			// in place and mark all words invalid - each word is cleared before it is re-validated.
			knownWordMasks[slot] = 0L;
		}
		// Not else-if: a recycled slot falls into this check so its first touch clears the word.
		if ((knownWordMasks[slot] & (1L << word)) == 0L) {
			// First touch of this word since recycle/invalidate: the stale bytes of the previous
			// section must never read as known - clear both word arrays before validating the bit.
			known[slot][word] = 0L;
			opaque[slot][word] = 0L;
			knownWordMasks[slot] |= 1L << word;
		} else if ((known[slot][word] & bit) != 0L) {
			return (opaque[slot][word] & bit) != 0L;
		}
		S section;
		if (sectionFrames[slot] == frame) {
			section = sections[slot];
		} else {
			section = loader.load(context, sx, sy, sz, x, y, z);
			sections[slot] = section;
			sectionFrames[slot] = frame;
			hasSectionRefs = true;
		}
		boolean opaqueHere;
		if (loader.missingOrAir(context, section)) {
			opaqueHere = false;
		} else {
			opaqueHere = loader.isOpaque(context, section, x, y, z);
		}
		knownWordMasks[slot] |= 1L << word;
		known[slot][word] |= bit;
		if (opaqueHere) opaque[slot][word] |= bit;
		else opaque[slot][word] &= ~bit;
		return opaqueHere;
	}
}
