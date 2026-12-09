package com.ephemera.mixin.common;

import com.ephemera.engine.common.BlockTraversalSetPool;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Reuses a ThreadLocal {@link LongOpenHashSet} inside
 * {@link BlockGetter#forEachBlockIntersectedBetween} instead of allocating a fresh hash set and
 * backing {@code long[]} on every moving entity tick (~84 MB on Server thread).
 *
 * <p>The whole traversal runs inside one {@link WrapMethod} {@code try/finally} frame so a
 * {@code visitor.visit} exception releases the borrowed set — the previous HEAD/RETURN
 * {@code @Inject} pair leaked the ThreadLocal slot on every throwing visit (the RETURN hook does
 * not run on exception paths), pinning an {@code inUse} set for the rest of the thread's life.
 * Identical target signature on MC 26.2 and 26.3
 * ({@code static boolean forEachBlockIntersectedBetween(Vec3, Vec3, AABB, BlockStepVisitor)}).
 */
@Mixin(BlockGetter.class)
public interface BlockGetterFastMixin {
	@WrapMethod(method = "forEachBlockIntersectedBetween")
	private static boolean ephemera$frameTraversal(
		Vec3 from, Vec3 to, AABB box, BlockGetter.BlockStepVisitor visitor, Operation<Boolean> original
	) {
		BlockTraversalSetPool.enterFrame();
		try {
			return original.call(from, to, box, visitor);
		} finally {
			BlockTraversalSetPool.exitFrame();
		}
	}

	@WrapOperation(
		method = "forEachBlockIntersectedBetween",
		at = @At(value = "NEW", target = "()Lit/unimi/dsi/fastutil/longs/LongOpenHashSet;")
	)
	private static LongOpenHashSet ephemera$borrowVisitedSet(Operation<LongOpenHashSet> original) {
		return BlockTraversalSetPool.borrow();
	}
}
