package com.ephemera.core.render;

/**
 * Per particle group lifecycle of a tick snapshot.
 *
 * <p>The engine bumps the simulation revision after every {@code ParticleEngine.tick}. The first
 * extraction of a new revision is a tick frame: it runs the existing CPU path, because tick frames
 * already carry the tick's work. The next extraction builds the snapshot, and every later
 * extraction of the same revision reuses it. A tick that already ran outside its own frame builds at
 * once, because more frames of the same revision are certain to follow. A light invalidation, a world change, a reload or a
 * snapshot older than {@link #MAX_AGE_NS} forces a rebuild. Not thread-safe; render thread only.
 */
public final class ParticleSnapshotState {
	public enum Mode {
		/** Existing per-particle CPU extraction. */
		CPU,
		/** Walk the particles once and write the snapshot. */
		BUILD,
		/** Cull and submit from the snapshot without walking the particles. */
		REUSE
	}

	/** Paused or very slow ticks still refresh light and sprites at least this often. */
	public static final long MAX_AGE_NS = 1_000_000_000L;

	private long seenRevision = Long.MIN_VALUE;
	private long builtRevision = Long.MIN_VALUE;
	private long builtGeneration = Long.MIN_VALUE;
	private long builtAtNs;
	private boolean valid;

	public Mode begin(long revision, long generation, long nowNs, boolean enabled) {
		return begin(revision, generation, nowNs, enabled, false);
	}

	/** @param spreadTick the simulation ran outside the frame of its tick */
	public Mode begin(long revision, long generation, long nowNs, boolean enabled, boolean spreadTick) {
		if (!enabled) {
			valid = false;
			seenRevision = revision;
			return Mode.CPU;
		}
		if (revision != seenRevision) {
			seenRevision = revision;
			valid = false;
			return spreadTick ? Mode.BUILD : Mode.CPU;
		}
		if (valid && builtRevision == revision && builtGeneration == generation && nowNs - builtAtNs < MAX_AGE_NS) {
			return Mode.REUSE;
		}
		valid = false;
		return Mode.BUILD;
	}

	public void built(long revision, long generation, long nowNs) {
		builtRevision = revision;
		builtGeneration = generation;
		builtAtNs = nowNs;
		valid = true;
	}

	public void invalidate() {
		valid = false;
	}

	public boolean valid() {
		return valid;
	}
}
