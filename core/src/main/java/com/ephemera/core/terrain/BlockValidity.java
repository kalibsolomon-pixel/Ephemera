package com.ephemera.core.terrain;

import java.util.Set;

/** Only JDK immutable sets have a membership contract that survives a later tick. */
public final class BlockValidity {
	private static final Class<?> SMALL = Set.of(Boolean.TRUE).getClass();
	private static final Class<?> LARGE = Set.of().getClass();

	private BlockValidity() {}

	public static boolean stable(Set<?> blocks) {
		return blocks != null && (blocks.getClass() == SMALL || blocks.getClass() == LARGE);
	}
}
