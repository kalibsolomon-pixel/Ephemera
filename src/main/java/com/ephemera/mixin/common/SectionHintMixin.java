package com.ephemera.mixin.common;

import com.ephemera.core.terrain.SectionHints;
import com.ephemera.engine.common.SectionHintAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(LevelChunkSection.class)
abstract class SectionHintMixin implements SectionHintAccess {
	@Unique private SectionHints.Slot ephemera$slot;

	@Override
	public SectionHints.Slot ephemera$hints(boolean create) {
		if (create && ephemera$slot == null) ephemera$slot = new SectionHints.Slot();
		return ephemera$slot;
	}

	@ModifyVariable(argsOnly = true, ordinal = 0, method = "setBlockState(IIILnet/minecraft/world/level/block/state/BlockState;Z)Lnet/minecraft/world/level/block/state/BlockState;",
		at = @At("HEAD"))
	private BlockState ephemera$invalidateBlock(BlockState state) {
		if (ephemera$slot != null) ephemera$slot.invalidate();
		return state;
	}

	@Inject(method = {"read", "recalcBlockCounts"}, at = @At("HEAD"))
	private void ephemera$invalidateSection(CallbackInfo ci) {
		if (ephemera$slot != null) ephemera$slot.invalidate();
	}
}
