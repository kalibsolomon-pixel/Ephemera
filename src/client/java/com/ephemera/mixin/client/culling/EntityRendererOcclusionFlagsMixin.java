package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.EntityOcclusionClassFlags;
import net.minecraft.client.renderer.entity.EntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(EntityRenderer.class)
abstract class EntityRendererOcclusionFlagsMixin implements EntityOcclusionClassFlags {
	@Unique private byte ephemera$vanillaFlag;
	@Unique private byte ephemera$stdShadowFlag;

	@Override
	public byte ephemera$vanillaFlag() {
		return ephemera$vanillaFlag;
	}

	@Override
	public void ephemera$setVanillaFlag(byte flag) {
		this.ephemera$vanillaFlag = flag;
	}

	@Override
	public byte ephemera$stdShadowFlag() {
		return ephemera$stdShadowFlag;
	}

	@Override
	public void ephemera$setStdShadowFlag(byte flag) {
		this.ephemera$stdShadowFlag = flag;
	}
}
