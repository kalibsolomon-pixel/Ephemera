package com.ephemera.mixin.client.engine;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Returns a shared identity {@code Matrix4f} for {@link TextureTransform#DEFAULT_TEXTURING}
 * instead of allocating a fresh {@code new Matrix4f()} on every {@code RenderType.prepare()} call.
 */
@Mixin(TextureTransform.class)
abstract class TextureTransformFastMixin {
	@Unique
	private static final Matrix4f EPHEMERA$IDENTITY = new Matrix4f();

	@WrapMethod(method = "createMatrix")
	private Matrix4f ephemera$reuseIdentityMatrix(Operation<Matrix4f> original) {
		if ((Object) this == TextureTransform.DEFAULT_TEXTURING) {
			return EPHEMERA$IDENTITY;
		}
		return original.call();
	}
}
