package com.ephemera.mixin.common.worldgen;

import com.google.common.collect.ImmutableList;
import java.util.List;
import net.minecraft.world.level.levelgen.SurfaceRules;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(targets = "net.minecraft.world.level.levelgen.SurfaceRules$SequenceRuleSource")
abstract class SurfaceRuleBuilderMixin {
	@Shadow @Final private List<SurfaceRules.RuleSource> sequence;

	// Keep the single-rule shortcut and bind every rule to this invocation's context.
	@Redirect(method = "apply(Lnet/minecraft/world/level/levelgen/SurfaceRules$Context;)Lnet/minecraft/world/level/levelgen/SurfaceRules$SurfaceRule;",
		at = @At(value = "INVOKE", target = "Lcom/google/common/collect/ImmutableList;builder()Lcom/google/common/collect/ImmutableList$Builder;"))
	private ImmutableList.Builder<SurfaceRules.SurfaceRule> ephemera$sizedRules() {
		return ImmutableList.builderWithExpectedSize(sequence.size());
	}
}
