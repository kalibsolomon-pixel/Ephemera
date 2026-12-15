package com.ephemera.mixin.client.backend;

import com.mojang.blaze3d.systems.ScissorState;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Shares one immutable disabled {@link ScissorState} singleton across {@link RenderType#prepare()}
 * calls whenever render-type scissoring is inactive (nearly all world/entity/block-entity draws),
 * eliminating ~2.1 MB/6 s of short-lived {@link ScissorState} copies.
 */
@Mixin(RenderType.class)
abstract class RenderTypeScissorFastMixin {
	@Unique
	private static final ScissorState EPHEMERA$DISABLED_SCISSOR = new ScissorState();

	@Redirect(
		method = "prepare",
		at = @At(
			value = "NEW",
			target = "(Lcom/mojang/blaze3d/systems/ScissorState;)Lcom/mojang/blaze3d/systems/ScissorState;"
		)
	)
	private static ScissorState ephemera$shareDisabledScissor(ScissorState source) {
		return source.enabled() ? new ScissorState(source) : EPHEMERA$DISABLED_SCISSOR;
	}
}
