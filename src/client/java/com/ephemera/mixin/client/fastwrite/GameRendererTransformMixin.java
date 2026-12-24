package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.FrameSubmitMatrixPool;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Camera bobbing and first-person item transforms are only used during this frame. */
@Mixin(GameRenderer.class)
abstract class GameRendererTransformMixin {
	@Unique private final Matrix4f ephemera$handInvScratch = new Matrix4f();
	@Unique private final Matrix4f ephemera$handInvInput = new Matrix4f();
	@Unique private final Matrix4f ephemera$handInvResult = new Matrix4f();
	@Unique private boolean ephemera$handInvValid;

	@Redirect(method = {"renderLevel", "renderItemInHand"},
		at = @At(value = "NEW", target = "()Lcom/mojang/blaze3d/vertex/PoseStack;"), require = 0)
	private PoseStack ephemera$cameraStack() {
		return FrameSubmitMatrixPool.freshStack();
	}

	@Redirect(method = "renderLevel",
		at = @At(value = "NEW", target = "(Lorg/joml/Matrix4fc;)Lorg/joml/Matrix4f;"), require = 0)
	private Matrix4f ephemera$projectionCopy(Matrix4fc projection) {
		return FrameSubmitMatrixPool.copyMatrix4f(projection);
	}

	@Redirect(method = "renderItemInHand",
		at = @At(value = "NEW", target = "()Lorg/joml/Matrix4f;"), require = 0)
	private Matrix4f ephemera$reuseHandInvDest() {
		return this.ephemera$handInvScratch;
	}

	@Redirect(method = "renderItemInHand",
		at = @At(value = "INVOKE", target = "Lorg/joml/Matrix4fc;invert(Lorg/joml/Matrix4f;)Lorg/joml/Matrix4f;"), require = 0)
	private Matrix4f ephemera$cachedInvertModelView(Matrix4fc src, Matrix4f dest) {
		return ephemera$cachedInvertImpl(src, dest);
	}

	@Redirect(method = "renderItemInHand",
		at = @At(value = "INVOKE", target = "Lorg/joml/Matrix4f;invert(Lorg/joml/Matrix4f;)Lorg/joml/Matrix4f;"), require = 0)
	private Matrix4f ephemera$cachedInvertConcreteModelView(Matrix4f src, Matrix4f dest) {
		return ephemera$cachedInvertImpl(src, dest);
	}

	@Unique
	private Matrix4f ephemera$cachedInvertImpl(Matrix4fc src, Matrix4f dest) {
		Matrix4f prev = this.ephemera$handInvInput;
		if (this.ephemera$handInvValid && ephemera$exactMatrixEquals(src, prev)) {
			return dest.set(this.ephemera$handInvResult);
		}
		prev.set(src);
		src.invert(this.ephemera$handInvResult);
		this.ephemera$handInvValid = true;
		return dest.set(this.ephemera$handInvResult);
	}

	@Unique
	private static boolean ephemera$exactMatrixEquals(Matrix4fc a, Matrix4f b) {
		return Float.floatToRawIntBits(a.m00()) == Float.floatToRawIntBits(b.m00())
			&& Float.floatToRawIntBits(a.m01()) == Float.floatToRawIntBits(b.m01())
			&& Float.floatToRawIntBits(a.m02()) == Float.floatToRawIntBits(b.m02())
			&& Float.floatToRawIntBits(a.m03()) == Float.floatToRawIntBits(b.m03())
			&& Float.floatToRawIntBits(a.m10()) == Float.floatToRawIntBits(b.m10())
			&& Float.floatToRawIntBits(a.m11()) == Float.floatToRawIntBits(b.m11())
			&& Float.floatToRawIntBits(a.m12()) == Float.floatToRawIntBits(b.m12())
			&& Float.floatToRawIntBits(a.m13()) == Float.floatToRawIntBits(b.m13())
			&& Float.floatToRawIntBits(a.m20()) == Float.floatToRawIntBits(b.m20())
			&& Float.floatToRawIntBits(a.m21()) == Float.floatToRawIntBits(b.m21())
			&& Float.floatToRawIntBits(a.m22()) == Float.floatToRawIntBits(b.m22())
			&& Float.floatToRawIntBits(a.m23()) == Float.floatToRawIntBits(b.m23())
			&& Float.floatToRawIntBits(a.m30()) == Float.floatToRawIntBits(b.m30())
			&& Float.floatToRawIntBits(a.m31()) == Float.floatToRawIntBits(b.m31())
			&& Float.floatToRawIntBits(a.m32()) == Float.floatToRawIntBits(b.m32())
			&& Float.floatToRawIntBits(a.m33()) == Float.floatToRawIntBits(b.m33());
	}
}
