package com.ephemera.engine.chunk;

import net.minecraft.core.SectionPos;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.function.BiPredicate;
import java.util.function.Function;

/** Initial sky source scan. The first occluded edge ends the column at its upper block. */
public final class SkyLightColumn {
	private SkyLightColumn() {}

	// Four bits per entry gives exactly one 16-block X row per word. Combining
	// the rows for this Z tests a whole column without decoding sixteen blocks.
	static boolean allZeroIndices(long[] words, int x, int z) {
		long indices = 0;
		for (int i = z; i < 256; i += 16) indices |= words[i];
		return (indices & (15L << (x * 4))) == 0;
	}

	public static void fill(ChunkAccess chunk, int minY, BitStorage heights, BiPredicate<BlockState, BlockState> occluded,
							Function<LevelChunkSection, long[]> packedRows) {
		BlockState air = Blocks.AIR.defaultBlockState();
		BlockState upper = air;
		int top = chunk.getHighestFilledSectionIndex();
		// Until the first mixed section all 256 columns have the same boundary state.
		// Carry it into that section, including the lower face of a transparent block.
		int sharedY = minY;
		for (; top >= 0; top--) {
			var section = chunk.getSection(top);
			if (section.hasOnlyAir()) {
				upper = air;
				continue;
			}
			if (section.getStates().bitsPerEntry() != 0) break;
			BlockState state = section.getBlockState(0, 15, 0);
			int offset = uniformEdge(upper, state, occluded);
			if (offset != 0) {
				sharedY = SectionPos.sectionToBlockCoord(chunk.getSectionYFromSectionIndex(top)) + offset;
				break;
			}
			upper = state;
		}
		if (top < 0 || sharedY != minY) {
			for (int i = 0; i < 256; i++) heights.set(i, sharedY - minY);
			return;
		}
		for (int i = 0; i < 256; i++) {
			int y = lowest(chunk, top, i & 15, i >> 4, minY, upper, air, occluded, packedRows);
			heights.set(i, Math.max(0, y - minY));
		}
	}

	private static int lowest(ChunkAccess chunk, int topSection, int x, int z, int minY, BlockState upper,
							  BlockState air, BiPredicate<BlockState, BlockState> occluded,
							  Function<LevelChunkSection, long[]> packedRows) {
		for (int s = topSection; s >= 0; s--) {
			var section = chunk.getSection(s);
			if (section.hasOnlyAir()) {
				upper = air;
				continue;
			}
			int base = SectionPos.sectionToBlockCoord(chunk.getSectionYFromSectionIndex(s));
			int bits = section.getStates().bitsPerEntry();
			long[] rows = bits == 4 ? packedRows.apply(section) : null;
			if (bits == 0 || (rows != null && allZeroIndices(rows, x, z))) {
				// Index zero is often air but can be any state. Check both faces as usual.
				BlockState state = section.getBlockState(x, 15, z);
				if (state == air && upper == air) continue;
				int offset = uniformEdge(upper, state, occluded);
				if (offset != 0) return base + offset;
				upper = state;
				continue;
			}
			for (int y = 15; y >= 0; y--) {
				BlockState lower = section.getBlockState(x, y, z);
				if ((upper != air || lower != air) && occluded.test(upper, lower)) return base + y + 1;
				// Only the verified vanilla four-bit layout supplies packed rows.
				// Within a run the entry edge and the first interior edge can differ
				// (e.g. bottom slabs). Every further edge has the same pair of states.
				if (rows != null && y > 0) {
					long mask = 15L << (x * 4);
					long index = rows[(y << 4) | z] & mask;
					if ((rows[((y - 1) << 4) | z] & mask) == index) {
						if (upper != lower && lower != air && occluded.test(lower, lower)) return base + y;
						do {
							y--;
						} while (y > 0 && (rows[((y - 1) << 4) | z] & mask) == index);
					}
				}
				upper = lower;
			}
		}
		return minY;
	}

	// The downward face of a bottom slab can close the second edge when the first is open.
	// All remaining edges in a single-value palette are identical to the second.
	private static int uniformEdge(BlockState upper, BlockState state, BiPredicate<BlockState, BlockState> occluded) {
		if (occluded.test(upper, state)) return 16;
		return upper != state && occluded.test(state, state) ? 15 : 0;
	}
}
