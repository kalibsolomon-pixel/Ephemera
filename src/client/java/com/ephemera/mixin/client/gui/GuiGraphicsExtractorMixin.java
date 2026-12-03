package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiItemStateCache;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.item.TrackingItemStackRenderState;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.world.entity.ItemOwner;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fc;
import org.joml.Matrix3x2fStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GuiGraphicsExtractor.class)
abstract class GuiGraphicsExtractorMixin {
	private static final String ITEM = "item(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;III)V";
	@Unique private static final Matrix3x2f EPHEMERA$IDENTITY_POSE = new Matrix3x2f();

	@Shadow @Final private Matrix3x2fStack pose;
	@Shadow @Final public GuiGraphicsExtractor.ScissorStack scissorStack;
	@Shadow @Final public GuiRenderState guiRenderState;

	@Unique private Matrix3x2f ephemera$lastPoseSnapshot;

	/**
	 * Returns an immutable {@link Matrix3x2f} snapshot matching {@code src}, sharing a single
	 * identity instance and reusing the last non-identity snapshot across consecutive HUD elements
	 * with unchanged transforms (~150 MiB/20s fewer Render-thread allocations).
	 */
	@Unique
	private Matrix3x2f ephemera$snapshotPose(Matrix3x2fc src) {
		float m00 = src.m00();
		float m01 = src.m01();
		float m10 = src.m10();
		float m11 = src.m11();
		float m20 = src.m20();
		float m21 = src.m21();
		if (m00 == 1.0f && m11 == 1.0f && m01 == 0.0f && m10 == 0.0f && m20 == 0.0f && m21 == 0.0f) {
			return EPHEMERA$IDENTITY_POSE;
		}
		Matrix3x2f last = ephemera$lastPoseSnapshot;
		if (last != null
			&& last.m00 == m00 && last.m01 == m01
			&& last.m10 == m10 && last.m11 == m11
			&& last.m20 == m20 && last.m21 == m21) {
			return last;
		}
		Matrix3x2f copy = new Matrix3x2f(m00, m01, m10, m11, m20, m21);
		ephemera$lastPoseSnapshot = copy;
		return copy;
	}

	@Redirect(
		method = {"innerFill", "innerBlit", "innerTiledBlit", "text", "item", "map", "createDefaultTextParameters"},
		at = @At(value = "NEW", target = "(Lorg/joml/Matrix3x2fc;)Lorg/joml/Matrix3x2f;"),
		require = 0
	)
	private Matrix3x2f ephemera$reusePoseSnapshot(Matrix3x2fc src) {
		return ephemera$snapshotPose(src);
	}

	@Inject(method = ITEM, at = @At("HEAD"), cancellable = true)
	private void ephemera$reuseResolvedItem(LivingEntity owner, Level level, ItemStack stack, int x, int y, int seed, CallbackInfo ci) {
		if (!GuiFeatures.get().itemStateCache || stack.isEmpty()) {
			return;
		}
		TrackingItemStackRenderState state = GuiItemStateCache.find(stack, level, owner, seed);
		if (state != null) {
			guiRenderState.addItem(new GuiItemRenderState(ephemera$snapshotPose(pose), state, x, y, scissorStack.peek()));
			ci.cancel();
		}
	}

	@WrapOperation(
		method = ITEM,
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/item/ItemModelResolver;updateForTopItem(Lnet/minecraft/client/renderer/item/ItemStackRenderState;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/ItemOwner;I)V")
	)
	private void ephemera$rememberResolvedItem(
		ItemModelResolver resolver, ItemStackRenderState state, ItemStack stack, ItemDisplayContext context,
		Level level, ItemOwner owner, int seed, Operation<Void> original
	) {
		original.call(resolver, state, stack, context, level, owner, seed);
		if (GuiFeatures.get().itemStateCache && state instanceof TrackingItemStackRenderState tracking
			&& (owner == null || owner instanceof LivingEntity)) {
			GuiItemStateCache.store(stack, level, (LivingEntity) owner, seed, tracking);
		}
	}
}
