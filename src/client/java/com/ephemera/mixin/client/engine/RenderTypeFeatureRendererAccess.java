package com.ephemera.mixin.client.engine;

import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The group {@code buildGroup} is filling, for the instanced-model preflight. */
@Mixin(RenderTypeFeatureRenderer.class)
public interface RenderTypeFeatureRendererAccess {
	@Accessor("currentGroup")
	RenderTypeFeatureRenderer.Group ephemera$currentGroup();
}
