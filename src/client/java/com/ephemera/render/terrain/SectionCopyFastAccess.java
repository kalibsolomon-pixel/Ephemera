package com.ephemera.render.terrain;

import net.minecraft.world.level.block.state.BlockState;

/**
 * Direct primitive-coordinate block access on immutable {@code SectionCopy} snapshots used
 * during chunk meshing.
 */
public interface SectionCopyFastAccess {
	BlockState ephemera$uniformState();
	void ephemera$buildHints();
	BlockState ephemera$getBlockState(int x, int y, int z);
}
