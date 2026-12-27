package com.ephemera.engine.chunk;

import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.ticks.ProtoChunkTicks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

final class SkyLightColumnTest {
	@BeforeAll
	static void bootstrap() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	private static final class CountingSection extends LevelChunkSection {
		int reads;
		long[] packedRows;

		CountingSection(BlockState state) {
			super(new PalettedContainer<>(state, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)), null);
		}

		@Override
		public BlockState getBlockState(int x, int y, int z) {
			reads++;
			return super.getBlockState(x, y, z);
		}
	}

	private static ProtoChunk chunk(int bottom, LevelChunkSection... sections) {
		return new ProtoChunk(new ChunkPos(7, -3), UpgradeData.EMPTY, sections,
			new ProtoChunkTicks<Block>(), new ProtoChunkTicks<Fluid>(),
			LevelHeightAccessor.create(bottom, sections.length * 16), null, null);
	}

	private static boolean occluded(BlockState upper, BlockState lower) {
		return lower.getLightDampening() != 0 || Shapes.faceShapeOccludes(
			LightEngine.getOcclusionShape(upper, Direction.DOWN), LightEngine.getOcclusionShape(lower, Direction.UP));
	}

	private static void compare(ProtoChunk chunk) {
		var expected = new ChunkSkyLightSources(chunk);
		expected.fillFrom(chunk);
		for (var section : chunk.getSections()) ((CountingSection) section).reads = 0;
		var heights = new SimpleBitStorage(10, 256);
		SkyLightColumn.fill(chunk, chunk.getMinY() - 1, heights, SkyLightColumnTest::occluded,
			section -> ((CountingSection) section).packedRows);
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				int actual = heights.get(x + z * 16) + chunk.getMinY() - 1;
				if (actual < chunk.getMinY()) actual = ChunkSkyLightSources.NEGATIVE_INFINITY;
				assertEquals(expected.getLowestSourceY(x, z), actual, "column " + x + ", " + z);
			}
		}
	}

	@Test
	void aNonzeroPaletteIndexAnywhereInTheColumnDisablesTheShortcut() {
		var storage = new SimpleBitStorage(4, 4096);
		for (int index = 0; index < 4096; index++) {
			int x = index & 15;
			int z = (index >> 4) & 15;
			assertTrue(SkyLightColumn.allZeroIndices(storage.getRaw(), x, z));
			storage.set(index, 1 << (index & 3));
			assertFalse(SkyLightColumn.allZeroIndices(storage.getRaw(), x, z));
			assertTrue(SkyLightColumn.allZeroIndices(storage.getRaw(), x ^ 1, z));
			assertTrue(SkyLightColumn.allZeroIndices(storage.getRaw(), x, z ^ 1));
			storage.set(index, 0);
		}
	}

	@Test
	void aSparseSectionChecksOnlyTheExceptionalColumnBlockByBlock() {
		for (var background : new BlockState[]{Blocks.AIR.defaultBlockState(), Blocks.GLASS.defaultBlockState(),
				Blocks.STONE_SLAB.defaultBlockState()}) {
			var section = new CountingSection(background);
			section.setBlockState(15, 0, 7, Blocks.STONE.defaultBlockState());
			var storage = new SimpleBitStorage(4, 4096);
			storage.set(7 * 16 + 15, 1);
			section.packedRows = storage.getRaw();
			compare(chunk(-16, section));
			assertTrue(section.reads <= 255 + 16, "reads " + section.reads);
		}
	}

	@Test
	void packedAirAndGlassRunsDecodeOncePerRunAndStillCheckTheSecondSlabFace() {
		var section = new CountingSection(Blocks.AIR.defaultBlockState());
		var storage = new SimpleBitStorage(4, 4096);
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				for (int y = 0; y < 8; y++) {
					boolean slab = x == z;
					section.setBlockState(x, y, z, (slab ? Blocks.STONE_SLAB : Blocks.GLASS).defaultBlockState());
					storage.set((y << 8) | (z << 4) | x, slab ? 1 : 2);
				}
			}
		}
		section.packedRows = storage.getRaw();
		compare(chunk(-32, section));
		assertEquals(512, section.reads, "one air run and one glass or slab run per column");
	}

	@Test
	void packedRunsMatchVanillaAcrossSectionsWithIndependentPalettes() {
		var random = new Random(841);
		var states = new BlockState[]{Blocks.AIR.defaultBlockState(), Blocks.GLASS.defaultBlockState(),
			Blocks.STONE_SLAB.defaultBlockState(), Blocks.WATER.defaultBlockState()};
		var sections = new CountingSection[6];
		for (int i = 0; i < sections.length; i++) {
			var storage = new SimpleBitStorage(4, 4096);
			var section = sections[i] = new CountingSection(states[i % 4]);
			for (int column = 0; column < 256; column++) {
				int index = 0;
				for (int y = 15; y >= 0; y--) {
					if (random.nextInt(4) == 0) index = random.nextInt(4);
					storage.set((y << 8) | column, index);
					section.setBlockState(column & 15, y, column >> 4, states[(index + i) % 4]);
				}
			}
			section.packedRows = storage.getRaw();
		}
		compare(chunk(-64, sections));
	}

	@Test
	void transparentSingleValueSectionsNeedOnlyOneBlockReadAboveTheFirstMixedSection() {
		var sections = new CountingSection[24];
		for (int i = 0; i < sections.length; i++) sections[i] = new CountingSection(Blocks.GLASS.defaultBlockState());
		compare(chunk(-64, sections));
		for (var section : sections) assertTrue(section.reads <= 1, "reads " + section.reads);
	}

	@Test
	void matchesVanillaForEmptyAndDampeningSectionsAndBothSlabFaces() {
		var slab = Blocks.STONE_SLAB.defaultBlockState();
		var air = Blocks.AIR.defaultBlockState();
		var states = new BlockState[]{air, Blocks.GLASS.defaultBlockState(), Blocks.WATER.defaultBlockState(),
			Blocks.STONE.defaultBlockState(), slab, slab.setValue(SlabBlock.TYPE, SlabType.TOP)};
		for (var lower : states) {
			for (var upper : states) {
				compare(chunk(-16, new CountingSection(lower), new CountingSection(upper)));
			}
		}
	}

	@Test
	void sparseMixedPalettesCrossNegativeAndPositiveSectionBoundaries() {
		var random = new Random(262);
		var states = new BlockState[]{Blocks.AIR.defaultBlockState(), Blocks.GLASS.defaultBlockState(),
			Blocks.WATER.defaultBlockState(), Blocks.STONE.defaultBlockState(), Blocks.OAK_STAIRS.defaultBlockState(),
			Blocks.STONE_SLAB.defaultBlockState(), Blocks.OAK_LEAVES.defaultBlockState()};
		for (int i = 0; i < 24; i++) {
			var sections = new CountingSection[8];
			for (int j = 0; j < sections.length; j++) {
				var section = new CountingSection(states[random.nextInt(2)]);
				for (int n = 0; n < j * 8; n++) {
					section.setBlockState(random.nextInt(16), random.nextInt(16), random.nextInt(16),
						states[random.nextInt(states.length)]);
				}
				sections[j] = section;
			}
			compare(chunk(i % 2 == 0 ? -64 : 32, sections));
		}
	}
}
