package com.ephemera.render.gui;

import com.ephemera.mixin.client.gui.ItemStackRenderStateAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.DynamicAtlasAllocator;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.item.TrackingItemStackRenderState;
import net.minecraft.client.resources.model.geometry.BakedQuad;

/**
 * Decides when an animated GUI item must be redrawn into {@code GuiItemAtlas}.
 * <p>
 * Vanilla discards the atlas slot of every item flagged animated at the end of each frame, so sprite
 * animated items (and enchantment glint items) are re-rendered every single frame. Sprite animation
 * only advances in {@code TextureManager.tick()}, so such items keep their slot and are redrawn when the
 * tick counter changes. Glint items animate with real time; they keep vanilla's every-frame redraw unless
 * glint pacing is enabled, in which case visible, moving glint advances at {@code guiGlintFps}.
 */
public final class GuiItemBakingManager {
	private static final int MAX_ANIMATED_REBAKES_PER_FRAME = 8;
	private static long textureTicks;
	private static long frameGlintNs;
	private static int animatedRebakesThisFrame;
	private static int readyAnimatedSeenThisFrame;
	private static boolean budgetDeferredThisFrame;
	private static int prevReadyAnimatedCount;
	private static int roundRobinOffset;
	private static boolean prevFrameDeferred;

	private GuiItemBakingManager() {}

	/** Resets the per-frame animated/foil atlas rebake budget and advances round-robin fairness. */
	public static void beginFrame() {
		if (budgetDeferredThisFrame && readyAnimatedSeenThisFrame > MAX_ANIMATED_REBAKES_PER_FRAME) {
			prevReadyAnimatedCount = readyAnimatedSeenThisFrame;
			roundRobinOffset = (roundRobinOffset + MAX_ANIMATED_REBAKES_PER_FRAME) % readyAnimatedSeenThisFrame;
			prevFrameDeferred = true;
		} else {
			prevReadyAnimatedCount = 0;
			roundRobinOffset = 0;
			prevFrameDeferred = false;
		}
		animatedRebakesThisFrame = 0;
		readyAnimatedSeenThisFrame = 0;
		budgetDeferredThisFrame = false;
		frameGlintNs = 0;
	}

	/** Package-private reset for deterministic unit tests. */
	static void resetForTest() {
		animatedRebakesThisFrame = 0;
		readyAnimatedSeenThisFrame = 0;
		budgetDeferredThisFrame = false;
		prevReadyAnimatedCount = 0;
		roundRobinOffset = 0;
		prevFrameDeferred = false;
		frameGlintNs = 0;
	}

	/**
	 * Decides whether the {@code slotIdx}-th ready animated/glint slot seen this frame may consume
	 * a rebake slot. When the previous frame deferred rebakes due to the per-frame cap, restricts
	 * rebakes to a rotating window of size {@link #MAX_ANIMATED_REBAKES_PER_FRAME} so slots beyond
	 * index 7/15 never starve at 60–120 FPS.
	 */
	static boolean tryConsumeRebakeSlot(boolean versionStale) {
		int slotIdx = readyAnimatedSeenThisFrame++;
		if (!versionStale) {
			return false;
		}
		if (animatedRebakesThisFrame >= MAX_ANIMATED_REBAKES_PER_FRAME) {
			budgetDeferredThisFrame = true;
			return false;
		}
		if (prevFrameDeferred && prevReadyAnimatedCount > MAX_ANIMATED_REBAKES_PER_FRAME) {
			int span = prevReadyAnimatedCount;
			int rel = slotIdx >= roundRobinOffset
				? (slotIdx - roundRobinOffset)
				: (slotIdx + span - roundRobinOffset);
			if (rel >= MAX_ANIMATED_REBAKES_PER_FRAME) {
				budgetDeferredThisFrame = true;
				return false;
			}
		}
		animatedRebakesThisFrame++;
		return true;
	}

	public static void onTextureTick() {
		textureTicks++;
	}

	public static long textureTicks() {
		return textureTicks;
	}

	/** Vanilla behavior: the slot is discarded after the frame exactly when the state is animated. */
	public static final int PLAN_VANILLA = 0;
	/** Animated, but this kind of animation is not paced: discard after the frame like vanilla. */
	public static final int PLAN_DISCARD = 1;
	/** Sprite-animated: keep the slot, redraw once per texture tick. */
	public static final int PLAN_KEEP = 2;
	/** Glint: keep the slot, redraw once per glint period. */
	public static final int PLAN_KEEP_FOIL = 3;

	/** Decides how the slot of {@code state} is handled; see {@link #discardAfterFrame} and {@link #afterLookup}. */
	public static int plan(boolean animated, TrackingItemStackRenderState state) {
		GuiFeatures features = GuiFeatures.get();
		if (!animated || !(features.animatedItemBaking || features.glintRateLimit)) {
			return PLAN_VANILLA;
		}
		if (hasFoil(state)) {
			return features.glintRateLimit ? PLAN_KEEP_FOIL : PLAN_DISCARD;
		}
		return features.animatedItemBaking ? PLAN_KEEP : PLAN_DISCARD;
	}

	/** The flag to pass to {@code DynamicAtlasAllocator.getOrAllocate} for this plan. */
	public static boolean discardAfterFrame(int plan, boolean animated) {
		return animated && plan != PLAN_KEEP && plan != PLAN_KEEP_FOIL;
	}

	/** Marks a kept slot stale when the content version it was drawn at is out of date. */
	public static void afterLookup(int plan, DynamicAtlasAllocator.Slot slot, TrackingItemStackRenderState state) {
		if ((plan != PLAN_KEEP && plan != PLAN_KEEP_FOIL) || !(slot instanceof GuiAtlasSlotState slotState)) {
			return;
		}
		boolean ready = slot.state() == DynamicAtlasAllocator.SlotState.READY;
		boolean foil = plan == PLAN_KEEP_FOIL;
		// Inspect materials on allocation only. The slot belongs to this model identity
		// until reassigned, and resource reloads rebuild the whole item atlas.
		if (foil && !ready) {
			slotState.ephemera$setStaticFoil(hasOnlyStaticQuads((ItemStackRenderStateAccessor) state));
		}
		long version = foil ? glintVersion(!slotState.ephemera$staticFoil()) : textureTicks;
		boolean versionStale = slotState.ephemera$contentVersion() != version;
		if (ready) {
			// Limit periodic refreshes with round-robin fairness so slots past index 7 never freeze.
			if (!tryConsumeRebakeSlot(versionStale)) {
				return;
			}
			slotState.ephemera$markStale();
			slotState.ephemera$setContentVersion(version);
		} else if (versionStale) {
			// Newly allocated slots always bake immediately.
			slotState.ephemera$setContentVersion(version);
		}
	}

	private static boolean hasOnlyStaticQuads(ItemStackRenderStateAccessor state) {
		var layers = state.ephemera$layers();
		int count = state.ephemera$activeLayerCount();
		for (int i = 0; i < count; i++) {
			GuiItemLayer layer = (GuiItemLayer) layers[i];
			if (layer.ephemera$hasSpecialRenderer()) return false;
			var quads = layer.ephemera$guiQuads();
			if (quads.isEmpty()) return false;
			for (int j = 0; j < quads.size(); j++) {
				if ((quads.get(j).materialInfo().flags() & BakedQuad.FLAG_ANIMATED) != 0) return false;
			}
		}
		return count > 0;
	}

	private static long glintVersion(boolean spriteAnimated) {
		// One glint instant for the whole hotbar. Crossing a period boundary halfway
		// through the slots would otherwise split one update across two frames.
		if (frameGlintNs == 0) frameGlintNs = System.nanoTime();
		var options = Minecraft.getInstance().options;
		double strength = options.glintStrength().get();
		double speed = options.glintSpeed().get();
		return foilVersion(frameGlintNs, GuiFeatures.get().glintPeriodNanos, strength, speed, textureTicks, spriteAnimated);
	}

	static long foilVersion(long nowNs, long periodNs, double strength, double speed, long tick, boolean spriteAnimated) {
		long glintStep = strength > 0.0 && speed > 0.0 ? nowNs / periodNs : 0;
		// Sprite animations on foil items still follow texture ticks, even with glint turned off.
		return glintStep * 0x9E3779B97F4A7C15L + (spriteAnimated ? tick : 0)
			^ Double.doubleToLongBits(strength) ^ Long.rotateLeft(Double.doubleToLongBits(speed), 23);
	}

	public static boolean hasFoil(ItemStackRenderState state) {
		ItemStackRenderStateAccessor accessor = (ItemStackRenderStateAccessor) state;
		ItemStackRenderState.LayerRenderState[] layers = accessor.ephemera$layers();
		int active = accessor.ephemera$activeLayerCount();
		for (int i = 0; i < active; i++) {
			if (((GuiItemLayer) layers[i]).ephemera$foilType() != ItemStackRenderState.FoilType.NONE) {
				return true;
			}
		}
		return false;
	}
}
