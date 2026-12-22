package com.ephemera.render.gui;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.gui.HudPacePolicy;
import com.mojang.blaze3d.platform.Window;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Lays the in-game HUD out once per display refresh instead of once per frame. Frames in between
 * draw the same vertices again, still on the GPU, over a new world image.
 *
 * <p>Screens and loading overlays are never held back. HUD elements that animate by frame time get the
 * time of the skipped frames too. Labels pinned to a place in the world must follow every camera move:
 * once HUD code asks for the camera's rotation or matrix, the HUD is only reused while the camera
 * stands still. Render thread only.
 */
public final class HudPacer {
	private static final HudPacePolicy POLICY = new HudPacePolicy();
	private static final HeldDelta DELTA = new HeldDelta();
	private static final long REFRESH_POLL_NS = 1_000_000_000L;

	private static @Nullable BooleanSupplier kept;
	private static @Nullable Runnable skippedLayout;
	private static boolean paceable;
	private static boolean reusing;
	private static boolean extracting;
	private static boolean unsafe;

	// What the kept HUD was laid out for.
	private static Object level;
	private static Object player;
	private static int width, height, guiScale, slot, target;
	private static boolean hidden, scoping, playerList;
	private static Object cameraType;
	private static boolean projects;
	private static double camX, camY, camZ;
	private static float camYaw, camPitch;

	private static int lastTick;
	private static long nextRefreshPoll = System.nanoTime();

	private HudPacer() {}

	/**
	 * Called where the in-game HUD is laid out. True to leave that out and draw the kept one. {@code layout}
	 * runs later if the kept one turns out to be gone by then.
	 */
	public static boolean reuse(Minecraft mc, DeltaTracker delta, Runnable layout) {
		reusing = false;
		skippedLayout = null;
		paceable = !unsafe && EphemeraCommon.config().guiHudRefreshPacing && mc.player != null
			&& mc.screen == null && mc.getOverlay() == null;
		if (!paceable) {
			forget();
			return false;
		}
		long now = System.nanoTime();
		if (now - nextRefreshPoll >= 0L) {
			nextRefreshPoll = now + REFRESH_POLL_NS;
			POLICY.refreshRate(mc.getWindow().getRefreshRate());
		}
		int tick = mc.gui.getGuiTicks();
		boolean tickFrame = tick != lastTick;
		lastTick = tick;
		DELTA.add(delta);
		if (POLICY.canReuse(now, tickFrame) && kept != null && current(mc) && kept.getAsBoolean()) {
			reusing = true;
			skippedLayout = layout;
			return true;
		}
		begin(mc, now);
		return false;
	}

	private static void begin(Minecraft mc, long now) {
		POLICY.built(now);
		remember(mc);
		projects = false;
		extracting = true;
	}

	/** Before the HUD is drawn: the world closed a texture that the kept one needs. */
	public static void layOutLate() {
		Runnable layout = skippedLayout;
		skippedLayout = null;
		reusing = false;
		if (layout == null) return;
		begin(Minecraft.getInstance(), System.nanoTime());
		layout.run();
		extracting = false;
	}

	/** Whether this frame draws the kept HUD, so nothing else needs to be laid out for it either. */
	public static boolean reusing() {
		return reusing;
	}

	/** The frame time to lay the HUD out with: everything since the last layout. */
	public static DeltaTracker delta(DeltaTracker delta) {
		return paceable ? DELTA : delta;
	}

	/** The camera's matrix or rotation was read. */
	public static void noteProjection() {
		if (extracting) projects = true;
	}

	/** Whether the renderer should keep this frame's vertices. */
	public static boolean wantsKeep() {
		return paceable && !reusing;
	}

	/** {@code usable} says whether the kept vertices can still be drawn, null if none were kept. */
	public static void keep(@Nullable BooleanSupplier usable) {
		kept = usable;
	}

	/** Another mod adds to the HUD outside of its layout. It would flicker, so stop pacing. */
	public static void foreignElements() {
		unsafe = true;
	}

	/** The HUD was drawn. */
	public static void endFrame() {
		if (!reusing) DELTA.reset();
		paceable = false;
		reusing = false;
		skippedLayout = null;
		extracting = false;
	}

	/** The HUD was laid out. The world, drawn after it, may read the camera freely. */
	public static void endLayout() {
		extracting = false;
	}

	/** Lets go of the world and the kept HUD. */
	public static void forget() {
		kept = null;
		level = null;
		player = null;
		DELTA.reset();
		POLICY.invalidate();
	}

	private static boolean current(Minecraft mc) {
		Window window = mc.getWindow();
		return level == mc.level && player == mc.player
			&& width == window.getWidth() && height == window.getHeight() && guiScale == window.getGuiScale()
			&& hidden == mc.options.hideGui && slot == mc.player.getInventory().getSelectedSlot()
			&& cameraType == mc.options.getCameraType() && scoping == mc.player.isScoping()
			&& playerList == mc.options.keyPlayerList.isDown() && target == target(mc)
			&& (!projects || cameraStill(mc.gameRenderer.getMainCamera()));
	}

	/** The crosshair is aimed every frame, and shows whether a full hit is ready for its target. */
	private static int target(Minecraft mc) {
		return mc.crosshairPickEntity != null ? mc.crosshairPickEntity.getId() : -1;
	}

	private static boolean cameraStill(Camera camera) {
		Vec3 at = camera.position();
		return at.x == camX && at.y == camY && at.z == camZ && camera.yRot() == camYaw && camera.xRot() == camPitch;
	}

	private static void remember(Minecraft mc) {
		Window window = mc.getWindow();
		level = mc.level;
		player = mc.player;
		width = window.getWidth();
		height = window.getHeight();
		guiScale = window.getGuiScale();
		hidden = mc.options.hideGui;
		slot = mc.player.getInventory().getSelectedSlot();
		cameraType = mc.options.getCameraType();
		scoping = mc.player.isScoping();
		playerList = mc.options.keyPlayerList.isDown();
		target = target(mc);
		Camera camera = mc.gameRenderer.getMainCamera();
		Vec3 at = camera.position();
		camX = at.x;
		camY = at.y;
		camZ = at.z;
		camYaw = camera.yRot();
		camPitch = camera.xRot();
	}

	/** Partial ticks of this frame, frame time of every frame since the last layout. */
	private static final class HeldDelta implements DeltaTracker {
		private DeltaTracker now = DeltaTracker.ZERO;
		private float gameTicks;
		private float realTicks;

		void add(DeltaTracker delta) {
			now = delta;
			gameTicks += delta.getGameTimeDeltaTicks();
			realTicks += delta.getRealtimeDeltaTicks();
		}

		void reset() {
			now = DeltaTracker.ZERO;
			gameTicks = 0f;
			realTicks = 0f;
		}

		@Override
		public float getGameTimeDeltaTicks() {
			return gameTicks;
		}

		@Override
		public float getGameTimeDeltaPartialTick(boolean ignoreFreeze) {
			return now.getGameTimeDeltaPartialTick(ignoreFreeze);
		}

		@Override
		public float getRealtimeDeltaTicks() {
			return realTicks;
		}
	}
}
