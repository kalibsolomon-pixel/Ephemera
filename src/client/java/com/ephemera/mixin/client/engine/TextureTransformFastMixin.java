package com.ephemera.mixin.client.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import net.minecraft.util.Util;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Returns a shared identity {@code Matrix4f} for {@link TextureTransform#DEFAULT_TEXTURING} and
 * caches the quantized per-tick immutable glint {@code Matrix4f} for the three enchantment glint
 * transforms on the render thread instead of allocating a fresh {@code Matrix4f} on every draw.
 */
@Mixin(TextureTransform.class)
abstract class TextureTransformFastMixin {
	@Shadow @Final private Supplier<Matrix4f> supplier;

	@Unique
	private static final Matrix4f EPHEMERA$IDENTITY = new Matrix4f();

	@Unique private long ephemera$cachedGlintTick = Long.MIN_VALUE;
	@Unique private Matrix4f ephemera$cachedGlintMatrix;

	/**
	 * @author Ephemera
	 * @reason Zero-allocation identity reuse for {@code DEFAULT_TEXTURING} and per-tick immutable
	 *         {@code Matrix4f} reuse for enchantment glint transforms.
	 */
	@Overwrite
	public Matrix4f createMatrix() {
		Object self = this;
		if (self == TextureTransform.DEFAULT_TEXTURING) {
			return EPHEMERA$IDENTITY;
		}
		if ((self == TextureTransform.GLINT_TEXTURING
				|| self == TextureTransform.ENTITY_GLINT_TEXTURING
				|| self == TextureTransform.ARMOR_ENTITY_GLINT_TEXTURING)
				&& RenderSystem.isOnRenderThread()) {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.gameRenderer != null) {
				long tick = (long) (Util.getMillis() * mc.gameRenderer.gameRenderState().optionsRenderState.glintSpeed * 8.0);
				Matrix4f cached = this.ephemera$cachedGlintMatrix;
				if (cached != null && tick == this.ephemera$cachedGlintTick) {
					return cached;
				}
				Matrix4f fresh = this.supplier.get();
				this.ephemera$cachedGlintTick = tick;
				this.ephemera$cachedGlintMatrix = fresh;
				return fresh;
			}
		}
		return this.supplier.get();
	}
}
