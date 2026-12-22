package com.ephemera.render.terrain;

import com.ephemera.core.terrain.SectionHints;
import com.ephemera.engine.common.SectionHintAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/** Classify only states with provably context-independent collision. */
public final class SectionHintBuilder {
	private SectionHintBuilder() {}

	private static final ClassValue<Boolean> ANIMATED = new ClassValue<>() {
		@Override protected Boolean computeValue(Class<?> type) {
			try {
				return type.getMethod("animateTick", BlockState.class, Level.class, BlockPos.class, RandomSource.class)
					.getDeclaringClass() != Block.class;
			} catch (ReflectiveOperationException e) {
				return true;
			}
		}
	};

	private static int classify(BlockState state) {
		if (state.isAir()) return SectionHints.EMPTY;
		Block block = state.getBlock();
		int flags = !state.getFluidState().isEmpty() || ANIMATED.get(block.getClass()) ? SectionHints.MAY_WORK : 0;
		if (block.getClass() == Block.class && !block.hasDynamicShape() && !state.hasLargeCollisionShape()) {
			if (state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) flags |= SectionHints.FULL;
			else if (state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) flags |= SectionHints.EMPTY;
		}
		return flags;
	}

	public static void build(SectionCopyFastAccess copy, SectionHints.Slot slot, long revision, long generation) {
		if (slot == null || slot.revision() != revision || generation != SectionHintAccess.Generation.current
			|| slot.get(generation) != null) return;
		SectionHints result = new SectionHints();
		BlockState uniform = copy.ephemera$uniformState();
		if (uniform != null) {
			result.fill(classify(uniform));
			slot.publish(revision, generation, result);
			return;
		}
		BlockState previous = null;
		int flags = 0;
		for (int i = 0; i < 4096; i++) {
			BlockState state = copy.ephemera$getBlockState(i & 15, i >>> 8, (i >>> 4) & 15);
			if (state != previous) {
				flags = classify(state);
				previous = state;
			}
			result.mark(i, flags);
		}
		slot.publish(revision, generation, result);
	}
}
