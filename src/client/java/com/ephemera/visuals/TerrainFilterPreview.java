package com.ephemera.visuals;

/** A temporary choice on the level renderer's sampler. Never changes either set of options. */
public final class TerrainFilterPreview {
	public interface Access {
		TerrainFilterPreview ephemera$terrainFilterPreview();
	}

	private int minecraftLevel;
	private int enhancedLevel;
	private boolean comparing;
	private boolean applied;

	/** Called when the renderer creates a terrain sampler, including after a resource reload. */
	public int select(int minecraftLevel, int enhancedLevel) {
		this.minecraftLevel = minecraftLevel;
		this.enhancedLevel = enhancedLevel;
		if (!available()) comparing = false;
		applied = comparing;
		return comparing ? minecraftLevel : enhancedLevel;
	}

	public boolean available() {
		return enhancedLevel > minecraftLevel;
	}

	public int minecraftLevel() { return minecraftLevel; }
	public int enhancedLevel() { return enhancedLevel; }
	public boolean comparing() { return comparing; }

	public void compare(boolean held) {
		comparing = held && available();
	}

	/** Repeated key events or a press and release in the same frame need no new sampler. */
	public boolean needsReset() {
		return comparing != applied;
	}
}
