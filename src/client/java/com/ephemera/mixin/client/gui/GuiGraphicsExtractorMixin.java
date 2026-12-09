package com.ephemera.mixin.client.gui;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiItemStateCache;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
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

	// Gui.extractRenderState constructs exactly one GuiGraphicsExtractor per frame (the only
	// construction site in the vanilla jar, in both MC 26.2 and 26.3) and discards it after
	// applyCursor, so its Matrix3x2fStack can be lent across frames: every handout clears the
	// stack back to identity, which also repairs any depth left behind by an exception
	// mid-extraction. GuiRenderState only ever receives copies of the pose values, so nothing
	// retains the shared stack past the extraction.
	@Unique private static Matrix3x2fStack ephemera$sharedPoseStack;
	@Unique private static volatile Thread ephemera$renderThread;
	@Unique private static int ephemera$stackGate = -1; // -1 = unknown, 1 = allowed, 0 = foreign mixins

	@Unique
	private static boolean ephemera$stackAllowed() {
		Thread cur = Thread.currentThread();
		if (cur != ephemera$renderThread) {
			if (ephemera$renderThread != null || !RenderSystem.isOnRenderThread()) {
				return false;
			}
			ephemera$renderThread = cur;
		}
		int gate = ephemera$stackGate;
		if (gate < 0) {
			gate = ClientMixinIntrospection.hasForeignMixins(GuiGraphicsExtractor.class) ? 0 : 1;
			ephemera$stackGate = gate;
		}
		return gate == 1;
	}

	/**
	 * Returns a reusable {@link Matrix3x2fStack} for {@code new Matrix3x2fStack(16)} in the
	 * extractor constructor, eliminating its eager {@code Matrix3x2f[15]} + 15-entry churn on
	 * every frame. {@code clear()} resets the stack pointer to 0 and the matrix to identity —
	 * exactly a fresh stack's state.
	 */
	@Redirect(
		method = "<init>(Lnet/minecraft/client/Minecraft;Lnet/minecraft/client/renderer/state/gui/GuiRenderState;II)V",
		at = @At(value = "NEW", target = "(I)Lorg/joml/Matrix3x2fStack;"),
		require = 1
	)
	private static Matrix3x2fStack ephemera$reuseMatrixStack(int stackSize) {
		if (stackSize != 16 || !ephemera$stackAllowed()) {
			return new Matrix3x2fStack(stackSize);
		}
		Matrix3x2fStack shared = ephemera$sharedPoseStack;
		if (shared == null) {
			shared = new Matrix3x2fStack(16);
			ephemera$sharedPoseStack = shared;
		}
		return shared.clear();
	}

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
