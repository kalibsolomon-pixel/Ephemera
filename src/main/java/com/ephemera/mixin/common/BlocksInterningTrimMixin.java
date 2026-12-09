package com.ephemera.mixin.common;

import com.ephemera.engine.StateInterning;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import net.minecraft.world.level.block.Blocks;

/**
 * One-shot {@link StateInterning#trim()} at the end of {@code Blocks.<clinit>}, which in MC 26.2
 * and 26.3 is where every vanilla block state is registered into {@code Block.BLOCK_STATE_REGISTRY}
 * and eagerly {@code initCache()}'d — the bootstrap peak of the canonical interning tables. All
 * interned canonical objects stay live via their owning states; clearing the tables afterwards
 * releases the hash arrays so dedicated servers and fresh sessions don't pin the bootstrap-sized
 * lookup tables forever (later interns, e.g. modded blocks and world-load states, rebuild the
 * tables at their natural working-set size).
 */
@Mixin(Blocks.class)
abstract class BlocksInterningTrimMixin {
	@Inject(method = "<clinit>", at = @At("TAIL"))
	private static void ephemera$trimInterningTables(CallbackInfo ci) {
		StateInterning.trim();
	}
}
