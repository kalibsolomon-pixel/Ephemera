package com.ephemera.render.backend;

import java.util.Arrays;

/**
 * Render-thread-only set-associative identity cache for immutable two-key texture binding
 * records (the {@code TextureViewAndSampler} shape): 64 sets x 4 ways, round-robin replacement,
 * closed entries reusable first. Pure Java twin of the proven MC 26.2 {@code GlRenderPassPool}
 * texture cache, kept Minecraft-free so the replacement policy stays unit-testable.
 *
 * <p>Identity hits return the cached record without allocating and without touching the closed
 * checks; every non-hit way probed on a miss scan drops at most one stale entry (a closed view or
 * sampler), so the table converges on the live binding set. Cached records are value-equal to
 * freshly allocated ones, so reusing them is behaviorally invisible to upload paths, which only
 * ever read the two carried references.
 */
public final class TextureBindingCache {
	/** Reports whether a cached key's underlying resource has been closed and can be evicted. */
	public interface KeyCheck {
		boolean isClosed(Object key);
	}

	/** Creates the record stored for a key pair on a cache miss. */
	public interface BindingFactory {
		Object create(Object view, Object sampler);
	}

	private static final int WAYS = 4;
	private static final int SETS = 64;
	private static final int SIZE = SETS * WAYS;

	private final Object[] views = new Object[SIZE];
	private final Object[] samplers = new Object[SIZE];
	private final Object[] bindings = new Object[SIZE];
	private final byte[] nextVictim = new byte[SETS];
	private final KeyCheck viewClosed;
	private final KeyCheck samplerClosed;
	private final BindingFactory factory;

	public TextureBindingCache(KeyCheck viewClosed, KeyCheck samplerClosed, BindingFactory factory) {
		this.viewClosed = viewClosed;
		this.samplerClosed = samplerClosed;
		this.factory = factory;
	}

	/**
	 * Returns the cached record for the identity pair, allocating and caching a fresh one on a
	 * miss. The miss scan evicts stale entries way by way before placing the new record, so the
	 * hit path stays allocation and virtual-call free.
	 */
	public Object getOrCreate(Object view, Object sampler) {
		int set = set(view, sampler);
		int base = set * WAYS;
		for (int i = base; i < base + WAYS; i++) {
			if (views[i] == view && samplers[i] == sampler) {
				return bindings[i];
			}
			Object cachedView = views[i];
			if (cachedView != null && (viewClosed.isClosed(cachedView) || samplerClosed.isClosed(samplers[i]))) {
				views[i] = null;
				samplers[i] = null;
				bindings[i] = null;
			}
		}
		Object created = factory.create(view, sampler);
		int free = -1;
		for (int i = base; i < base + WAYS; i++) {
			if (views[i] == null) {
				free = i;
				break;
			}
		}
		if (free < 0) {
			int victim = nextVictim[set];
			nextVictim[set] = (byte) ((victim + 1) & (WAYS - 1));
			free = base + victim;
		}
		views[free] = view;
		samplers[free] = sampler;
		bindings[free] = created;
		return created;
	}

	/** Drops every cached record so closed resources are never retained across reloads. */
	public void clear() {
		Arrays.fill(views, null);
		Arrays.fill(samplers, null);
		Arrays.fill(bindings, null);
		Arrays.fill(nextVictim, (byte) 0);
	}

	private static int set(Object view, Object sampler) {
		int hash = System.identityHashCode(view) * 0x9E3779B1 + System.identityHashCode(sampler);
		return (hash ^ (hash >>> 15)) & (SETS - 1);
	}

	/** Set index for a key pair; package-private so tests can build same-set collisions. */
	static int setIndex(Object view, Object sampler) {
		return set(view, sampler);
	}

	/** Total capacity across all sets ({@value SETS} sets x {@value WAYS} ways). */
	public static int capacity() {
		return SIZE;
	}
}
