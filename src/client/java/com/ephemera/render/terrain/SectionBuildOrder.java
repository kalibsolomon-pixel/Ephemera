package com.ephemera.render.terrain;

import java.util.concurrent.atomic.AtomicLong;

/** Orders section snapshots at task creation, before worker execution and budgeted layer uploads. */
public final class SectionBuildOrder {
	private static final AtomicLong ISSUED = new AtomicLong();

	private SectionBuildOrder() {}

	public static long issue() {
		return ISSUED.incrementAndGet();
	}

	/** A recycled section must reject even its most recently scheduled, still pending build. */
	public static long resetThrough() {
		return ISSUED.get();
	}

	public static boolean stale(long publishedThrough, long candidate) {
		return candidate != 0 && candidate <= publishedThrough;
	}

	/** Zero denotes a mesh supplied outside the normal compile task. */
	public interface Tagged {
		void ephemera$setBuildId(long id);
		long ephemera$buildId();
	}
}
