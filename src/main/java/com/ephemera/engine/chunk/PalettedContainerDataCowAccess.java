package com.ephemera.engine.chunk;

/**
 * Monotonic copy-on-write sharing flag on {@code PalettedContainer.Data}.
 *
 * <p>A {@code Data} instance is born unshared ({@code false}) and transitions at most once to
 * shared ({@code true}) when {@code PalettedContainer.copy()} shares it with a snapshot. Because
 * the flag is never cleared, mutators detach into a fresh unshared {@code Data} copy without
 * lost-update races against concurrent readers or copiers.
 */
public interface PalettedContainerDataCowAccess {
	boolean ephemera$isShared();

	void ephemera$markShared();
}
