package com.ephemera.mixin.client.engine;

import java.util.function.Supplier;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Returns a shared identity {@code Matrix4f} for {@link TextureTransform#DEFAULT_TEXTURING}
 * instead of allocating a fresh {@code new Matrix4f()} (or a {@code @WrapMethod} {@code Operation}
 * closure) on every {@code RenderType.prepare()} call.
 */
@Mixin(TextureTransform.class)
abstract class TextureTransformFastMixin {
	@Shadow @Final private Supplier<Matrix4f> supplier;

	@Unique
	private static final Matrix4f EPHEMERA$IDENTITY = new Matrix4f();

	/**
	 * @author Ephemera
	 * @reason Truly zero-allocation identity reuse for {@code DEFAULT_TEXTURING}.
	 */
	@Overwrite
	public Matrix4f createMatrix() {
		if ((Object) this == TextureTransform.DEFAULT_TEXTURING) {
			return EPHEMERA$IDENTITY;
		}
		return this.supplier.get();
	}
}
