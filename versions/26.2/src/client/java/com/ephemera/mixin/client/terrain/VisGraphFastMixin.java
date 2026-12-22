package com.ephemera.mixin.client.terrain;

import com.ephemera.EphemeraCommon;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.BitSet;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.client.renderer.chunk.VisibilitySet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Replaces {@link VisGraph}'s {@code BitSet} ({@code expandTo} bounds checks), per-component
 * {@code IntArrayFIFOQueue} and {@code EnumSet<Direction>} allocations, and switch-based neighbor
 * lookups with a flat {@code long[64]} bitset, a thread-local {@code short[4096]} BFS queue, and
 * 6-bit face masks. Uses {@code @Overwrite} on {@code setOpaque} so chunk compile workers allocate
 * zero {@code Operation} / {@code CallbackInfo} objects per opaque block (up to 4,096 per section).
 */
@Mixin(VisGraph.class)
abstract class VisGraphFastMixin implements com.ephemera.render.terrain.ReusableVisGraph {
	@Override
	public void ephemera$resetGraph() {
		empty = 4096;
		bitSet.clear();
		java.util.Arrays.fill(ephemera$bits, 0L);
	}

	@Unique private static final ThreadLocal<short[]> EPHEMERA$BFS_QUEUE = ThreadLocal.withInitial(() -> new short[4096]);
	@Unique private static final int EPHEMERA$WEST_BIT = 1 << Direction.WEST.ordinal();
	@Unique private static final int EPHEMERA$EAST_BIT = 1 << Direction.EAST.ordinal();
	@Unique private static final int EPHEMERA$NORTH_BIT = 1 << Direction.NORTH.ordinal();
	@Unique private static final int EPHEMERA$SOUTH_BIT = 1 << Direction.SOUTH.ordinal();
	@Unique private static final int EPHEMERA$DOWN_BIT = 1 << Direction.DOWN.ordinal();
	@Unique private static final int EPHEMERA$UP_BIT = 1 << Direction.UP.ordinal();

	@Shadow @Final private static Direction[] DIRECTIONS;
	@Shadow @Final private static int[] INDEX_OF_EDGES;
	@Shadow @Final private BitSet bitSet;
	@Shadow private int empty;

	@Unique private final boolean ephemera$useFast = EphemeraCommon.config().terrainBitmaskMeshing;
	@Unique private final long[] ephemera$bits = new long[64];

	/**
	 * @author Ephemera
	 * @reason Eliminates per-opaque-block {@code Operation} allocation during chunk compilation while
	 *         preserving vanilla {@code BitSet} fallback when {@code terrainBitmaskMeshing} is disabled.
	 */
	@Overwrite
	public void setOpaque(BlockPos pos) {
		int idx = (pos.getX() & 15) | ((pos.getZ() & 15) << 4) | ((pos.getY() & 15) << 8);
		if (!this.ephemera$useFast) {
			this.bitSet.set(idx, true);
			this.empty--;
			return;
		}
		this.ephemera$bits[idx >>> 6] |= 1L << idx;
		this.empty--;
	}

	@WrapMethod(method = "resolve")
	private VisibilitySet ephemera$fastResolve(Operation<VisibilitySet> original) {
		if (!this.ephemera$useFast) {
			return original.call();
		}
		VisibilitySet result = new VisibilitySet();
		int emp = this.empty;
		if (4096 - emp < 256) {
			result.setAll(true);
			return result;
		}
		if (emp == 0) {
			result.setAll(false);
			return result;
		}

		long[] bits = this.ephemera$bits;
		short[] queue = EPHEMERA$BFS_QUEUE.get();
		int[] edges = INDEX_OF_EDGES;
		Direction[] dirs = DIRECTIONS;

		for (int e = 0, edgeLen = edges.length; e < edgeLen; e++) {
			int start = edges[e];
			if ((bits[start >>> 6] & (1L << start)) != 0L) {
				continue;
			}
			bits[start >>> 6] |= 1L << start;
			int head = 0;
			int tail = 1;
			queue[0] = (short) start;
			int faceMask = 0;

			while (head < tail) {
				int idx = queue[head++] & 0xFFF;
				int x = idx & 15;
				int z = (idx >>> 4) & 15;
				int y = idx >>> 8;

				if (x == 0) {
					faceMask |= EPHEMERA$WEST_BIT;
				} else {
					int n = idx - 1;
					int w = n >>> 6;
					long bit = 1L << n;
					if ((bits[w] & bit) == 0L) {
						bits[w] |= bit;
						queue[tail++] = (short) n;
					}
				}
				if (x == 15) {
					faceMask |= EPHEMERA$EAST_BIT;
				} else {
					int n = idx + 1;
					int w = n >>> 6;
					long bit = 1L << n;
					if ((bits[w] & bit) == 0L) {
						bits[w] |= bit;
						queue[tail++] = (short) n;
					}
				}

				if (z == 0) {
					faceMask |= EPHEMERA$NORTH_BIT;
				} else {
					int n = idx - 16;
					int w = n >>> 6;
					long bit = 1L << n;
					if ((bits[w] & bit) == 0L) {
						bits[w] |= bit;
						queue[tail++] = (short) n;
					}
				}
				if (z == 15) {
					faceMask |= EPHEMERA$SOUTH_BIT;
				} else {
					int n = idx + 16;
					int w = n >>> 6;
					long bit = 1L << n;
					if ((bits[w] & bit) == 0L) {
						bits[w] |= bit;
						queue[tail++] = (short) n;
					}
				}

				if (y == 0) {
					faceMask |= EPHEMERA$DOWN_BIT;
				} else {
					int n = idx - 256;
					int w = n >>> 6;
					long bit = 1L << n;
					if ((bits[w] & bit) == 0L) {
						bits[w] |= bit;
						queue[tail++] = (short) n;
					}
				}
				if (y == 15) {
					faceMask |= EPHEMERA$UP_BIT;
				} else {
					int n = idx + 256;
					int w = n >>> 6;
					long bit = 1L << n;
					if ((bits[w] & bit) == 0L) {
						bits[w] |= bit;
						queue[tail++] = (short) n;
					}
				}
			}

			int m1 = faceMask;
			while (m1 != 0) {
				int i1 = Integer.numberOfTrailingZeros(m1);
				m1 &= m1 - 1;
				Direction d1 = dirs[i1];
				result.set(d1, d1, true);
				int m2 = m1;
				while (m2 != 0) {
					int i2 = Integer.numberOfTrailingZeros(m2);
					m2 &= m2 - 1;
					result.set(d1, dirs[i2], true);
				}
			}
		}

		return result;
	}
}
