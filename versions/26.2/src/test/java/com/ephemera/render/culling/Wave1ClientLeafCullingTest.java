package com.ephemera.render.culling;

import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Leaf depth culling must never look more than one block past the leaf's own section: vanilla
 * re-meshes only the ±1 neighbor sections of a changed block, so a farther lookahead leaves a
 * stale culled face (a floating hole) when that distant leaf is broken.
 */
class Wave1ClientLeafCullingTest {
	@BeforeAll
	static void bootstrap() {
		// The classes under test hold Minecraft statics (BlockPos / Direction) in their initializers.
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	@Test
	void lookaheadStopsOneBlockPastSectionBoundary() {
		// Leaf at local 15 looking +: only the first block of the next section.
		assertEquals(1, BlockStateCullingManager.sectionLookahead(15, 1));
		// Leaf at local 0 looking -: only the last block of the previous section.
		assertEquals(1, BlockStateCullingManager.sectionLookahead(0, -1));
		// Interior leaf: rest of its section plus one.
		assertEquals(16, BlockStateCullingManager.sectionLookahead(0, 1));
		assertEquals(16, BlockStateCullingManager.sectionLookahead(15, -1));
		assertEquals(4, BlockStateCullingManager.sectionLookahead(12, 1));
		assertEquals(13, BlockStateCullingManager.sectionLookahead(12, -1));
	}

	@Test
	void negativeCoordinatesUseFloorSections() {
		// -1 is local 15 of section -1; -16 is local 0 of section -1.
		assertEquals(1, BlockStateCullingManager.sectionLookahead(-1, 1));
		assertEquals(16, BlockStateCullingManager.sectionLookahead(-1, -1));
		assertEquals(1, BlockStateCullingManager.sectionLookahead(-16, -1));
		assertEquals(16, BlockStateCullingManager.sectionLookahead(-16, 1));
	}

	@Test
	void everyCheckedBlockIsWithinOneOfTheLeafSection() {
		for (int coord = -40; coord <= 40; coord++) {
			int section = Math.floorDiv(coord, 16);
			for (int step : new int[] {-1, 1}) {
				int limit = BlockStateCullingManager.sectionLookahead(coord, step);
				assertTrue(limit >= 1, "always inspects the adjacent block");
				int farthest = coord + step * limit;
				int lo = section * 16 - 1;
				int hi = section * 16 + 16;
				assertTrue(farthest >= lo && farthest <= hi, "coord " + coord + " step " + step + " reaches " + farthest);
			}
		}
	}

	@Test
	void axisSelectsMatchingCoordinate() {
		assertEquals(1, BlockStateCullingManager.lookaheadLimit(15, 0, 0, Direction.EAST));
		assertEquals(16, BlockStateCullingManager.lookaheadLimit(15, 0, 0, Direction.WEST));
		assertEquals(1, BlockStateCullingManager.lookaheadLimit(0, 31, 0, Direction.UP));
		assertEquals(1, BlockStateCullingManager.lookaheadLimit(0, 0, 32, Direction.NORTH));
		assertEquals(16, BlockStateCullingManager.lookaheadLimit(0, 0, 32, Direction.SOUTH));
	}
}
