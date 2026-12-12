package com.ephemera.mixin.client.gui;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiItemStateCache;
import com.ephemera.render.gui.GuiSharedPoseStack;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import net.minecraft.ReportedException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.item.TrackingItemStackRenderState;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fc;
import org.joml.Matrix3x2fStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(GuiGraphicsExtractor.class)
abstract class GuiGraphicsExtractorMixin {
	@Unique private static final Matrix3x2f EPHEMERA$IDENTITY_POSE = new Matrix3x2f();
	// Render-thread 64-slot direct-mapped cache of immutable non-identity Matrix3x2f pose snapshots
	// across frames (eliminates ~22 MB/6s of InventoryScreen/container pose copies).
	@Unique private static final int EPHEMERA$POSE_CACHE_SLOTS = 64;
	@Unique private static final int EPHEMERA$POSE_CACHE_MASK = EPHEMERA$POSE_CACHE_SLOTS - 1;
	@Unique private static final Matrix3x2f[] EPHEMERA$POSE_CACHE = new Matrix3x2f[EPHEMERA$POSE_CACHE_SLOTS];

	@Shadow @Final private Minecraft minecraft;
	@Shadow @Final private Matrix3x2fStack pose;
	@Shadow @Final public GuiGraphicsExtractor.ScissorStack scissorStack;
	@Shadow @Final public GuiRenderState guiRenderState;

	@Unique private Matrix3x2f ephemera$lastPoseSnapshot;

	// Gui.extractRenderState constructs vanilla's single outer GuiGraphicsExtractor per frame
	// and discards it after applyCursor. Lending is scoped via GuiSharedPoseStack so any nested
	// or out-of-band extractor constructed by a third-party mod always receives a private stack.
	@Unique private static volatile Thread ephemera$renderThread;
	@Unique private static int ephemera$stackGate = -1; // -1 = unknown, 1 = allowed, 0 = foreign mixins

	@Unique
	private static boolean ephemera$isRenderThread() {
		Thread cur = Thread.currentThread();
		if (cur == ephemera$renderThread) {
			return true;
		}
		if (ephemera$renderThread == null && RenderSystem.isOnRenderThread()) {
			ephemera$renderThread = cur;
			return true;
		}
		return false;
	}

	@Unique
	private static boolean ephemera$stackAllowed() {
		if (!ephemera$isRenderThread()) {
			return false;
		}
		int gate = ephemera$stackGate;
		if (gate < 0) {
			gate = ClientMixinIntrospection.hasForeignMixins(GuiGraphicsExtractor.class) ? 0 : 1;
			ephemera$stackGate = gate;
		}
		return gate == 1;
	}

	/**
	 * Returns a reusable {@link Matrix3x2fStack} for {@code new Matrix3x2fStack(16)} during
	 * vanilla's outer {@code Gui.extractRenderState} call, eliminating its eager
	 * {@code Matrix3x2f[15]} + 15-entry churn on every frame while giving nested or third-party
	 * extractors fresh private stacks.
	 */
	@Redirect(
		method = "<init>(Lnet/minecraft/client/Minecraft;Lnet/minecraft/client/renderer/state/gui/GuiRenderState;II)V",
		at = @At(value = "NEW", target = "(I)Lorg/joml/Matrix3x2fStack;"),
		require = 1
	)
	private static Matrix3x2fStack ephemera$reuseMatrixStack(int stackSize) {
		return GuiSharedPoseStack.acquire(stackSize, ephemera$stackAllowed());
	}

	/**
	 * Returns an immutable {@link Matrix3x2f} snapshot matching {@code src}, sharing a single
	 * identity instance, reusing the last snapshot, and consulting a render-thread 64-slot cache
	 * for repeating container/HUD translations (exact raw float bit equality).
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
		int b00 = Float.floatToRawIntBits(m00);
		int b01 = Float.floatToRawIntBits(m01);
		int b10 = Float.floatToRawIntBits(m10);
		int b11 = Float.floatToRawIntBits(m11);
		int b20 = Float.floatToRawIntBits(m20);
		int b21 = Float.floatToRawIntBits(m21);
		Matrix3x2f last = ephemera$lastPoseSnapshot;
		if (last != null
			&& Float.floatToRawIntBits(last.m00) == b00 && Float.floatToRawIntBits(last.m01) == b01
			&& Float.floatToRawIntBits(last.m10) == b10 && Float.floatToRawIntBits(last.m11) == b11
			&& Float.floatToRawIntBits(last.m20) == b20 && Float.floatToRawIntBits(last.m21) == b21) {
			return last;
		}
		if (ephemera$isRenderThread()) {
			int h = b20 * 0x9E3779B9 ^ b21 * 0x85EBCA6B ^ b00 * 31 ^ b11 * 17 ^ b01 ^ b10;
			int slot = (h ^ (h >>> 16)) & EPHEMERA$POSE_CACHE_MASK;
			Matrix3x2f cached = EPHEMERA$POSE_CACHE[slot];
			if (cached != null
				&& Float.floatToRawIntBits(cached.m00) == b00 && Float.floatToRawIntBits(cached.m01) == b01
				&& Float.floatToRawIntBits(cached.m10) == b10 && Float.floatToRawIntBits(cached.m11) == b11
				&& Float.floatToRawIntBits(cached.m20) == b20 && Float.floatToRawIntBits(cached.m21) == b21) {
				ephemera$lastPoseSnapshot = cached;
				return cached;
			}
			Matrix3x2f copy = new Matrix3x2f(m00, m01, m10, m11, m20, m21);
			EPHEMERA$POSE_CACHE[slot] = copy;
			ephemera$lastPoseSnapshot = copy;
			return copy;
		}
		Matrix3x2f copy = new Matrix3x2f(m00, m01, m10, m11, m20, m21);
		ephemera$lastPoseSnapshot = copy;
		return copy;
	}

	@Redirect(
		method = {"innerFill", "innerBlit", "innerTiledBlit", "text", "map", "createDefaultTextParameters"},
		at = @At(value = "NEW", target = "(Lorg/joml/Matrix3x2fc;)Lorg/joml/Matrix3x2f;"),
		require = 0
	)
	private Matrix3x2f ephemera$reusePoseSnapshot(Matrix3x2fc src) {
		return ephemera$snapshotPose(src);
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates per-slot {@code CallbackInfo} and {@code @WrapOperation} allocations
	 *         (~15 MB / 6s in inventory/HUD scenes) while preserving exact vanilla item resolution,
	 *         {@link GuiItemStateCache} reuse, and {@link ReportedException} crash details.
	 */
	@Overwrite
	private void item(LivingEntity owner, Level level, ItemStack stack, int x, int y, int seed) {
		if (stack.isEmpty()) {
			return;
		}
		boolean cacheEnabled = GuiFeatures.get().itemStateCache;
		TrackingItemStackRenderState state = cacheEnabled
			? GuiItemStateCache.find(stack, level, owner, seed)
			: null;
		if (state == null) {
			state = new TrackingItemStackRenderState();
			this.minecraft.getItemModelResolver().updateForTopItem(state, stack, ItemDisplayContext.GUI, level, owner, seed);
			if (cacheEnabled) {
				GuiItemStateCache.store(stack, level, owner, seed, state);
			}
		}
		try {
			this.guiRenderState.addItem(new GuiItemRenderState(ephemera$snapshotPose(this.pose), state, x, y, this.scissorStack.peek()));
		} catch (Throwable t) {
			CrashReport report = CrashReport.forThrowable(t, "Rendering item");
			CrashReportCategory category = report.addCategory("Item being rendered");
			category.setDetail("Item Type", () -> String.valueOf(stack.getItem()));
			category.setDetail("Item Components", () -> String.valueOf(stack.getComponents()));
			category.setDetail("Item Foil", () -> String.valueOf(stack.hasFoil()));
			throw new ReportedException(report);
		}
	}
}
