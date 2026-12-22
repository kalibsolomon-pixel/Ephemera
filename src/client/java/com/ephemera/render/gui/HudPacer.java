package com.ephemera.render.gui;

import com.ephemera.core.gui.HudPacePolicy;
import com.ephemera.platform.RenderPlatform;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.WindowRenderState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Lays the in-game HUD out once per display refresh instead of once per frame. Frames in between
 * draw the same vertices again, still on the GPU, over a new world image.
 *
 * <p>{@code GameRenderer.extract} asks {@link #skip} before the HUD is extracted. If the kept
 * vertices turn out to be unusable later in the same frame (the world just grew a font page, say),
 * {@link #extractLate} runs the extraction that was skipped. Screens and loading overlays are never
 * held back. HUD elements that animate by frame time get the time of the skipped frames too.
 *
 * <p>Labels pinned to a place in the world (waypoints of other mods) must follow every camera move.
 * They ask the camera for its matrix while the HUD is extracted ({@link #noteProjection}); from then
 * on the HUD is only reused while the camera stands still.
 *
 * <p>Render thread only.
 */
public final class HudPacer {
	private static final HudPacePolicy POLICY = new HudPacePolicy();
	private static final HeldDelta DELTA = new HeldDelta();
	private static final long REFRESH_POLL_NS = 1_000_000_000L;

	private static boolean skipped;
	private static boolean paceable;
	private static boolean kept;
	private static @Nullable Runnable skippedExtraction;

	// What the kept HUD was laid out for.
	private static long epoch;
	private static Object level;
	private static Object player;
	private static int width, height, guiScale, slot, target;
	private static boolean hidden, scoping, playerList;
	private static Object cameraType;
	private static boolean extracting;
	private static boolean projects;
	private static double camX, camY, camZ;
	private static float camYaw, camPitch, camFov;

	private static int lastTick;
	private static long nextRefreshPoll;

	private HudPacer() {}

	/** True to leave out this frame's HUD extraction. {@code extraction} runs it later if needed. */
	public static boolean skip(Minecraft mc, DeltaTracker delta, boolean inWorld, Runnable extraction) {
		skipped = false;
		skippedExtraction = null;
		paceable = GuiFeatures.get().hudRefreshPacing && inWorld && mc.player != null
			&& mc.gui.screen() == null && mc.gui.overlay() == null;
		if (!paceable) {
			forget();
			return false;
		}
		long now = System.nanoTime();
		if (now - nextRefreshPoll >= 0L) {
			nextRefreshPoll = now + REFRESH_POLL_NS;
			POLICY.refreshRate(RenderPlatform.refreshRate(mc));
		}
		int tick = mc.gui.hud.getGuiTicks();
		boolean tickFrame = tick != lastTick;
		lastTick = tick;
		DELTA.add(delta);
		if (POLICY.canReuse(now, tickFrame) && kept && current(mc)) {
			skipped = true;
			skippedExtraction = extraction;
			return true;
		}
		POLICY.built(now);
		remember(mc);
		return false;
	}

	/** The frame time to lay the HUD out with: everything since the last layout. */
	public static DeltaTracker delta(DeltaTracker delta) {
		return paceable ? DELTA : delta;
	}

	/** Around every extraction. Afterwards the next one starts counting frame time from here. */
	public static void extracting(boolean now) {
		extracting = now;
		if (now) {
			projects = false;
		} else {
			DELTA.reset();
		}
	}

	/** The camera's matrices or rotation were read. */
	public static void noteProjection() {
		if (extracting) projects = true;
	}

	/** This frame has no HUD state of its own and must draw the kept vertices. */
	public static boolean reusing() {
		return skipped;
	}

	/** Whether the kept vertices still match the textures they point at. */
	public static boolean usable() {
		return kept && epoch == GuiRetainedFrameInvalidator.epoch();
	}

	public static void extractLate() {
		Runnable extraction = skippedExtraction;
		skipped = false;
		skippedExtraction = null;
		if (extraction != null) {
			Minecraft mc = Minecraft.getInstance();
			POLICY.built(System.nanoTime());
			remember(mc);
			extraction.run();
		}
	}

	/** Whether the renderer should keep this frame's vertices. */
	public static boolean wantsKeep() {
		return paceable;
	}

	public static void kept(boolean ok) {
		kept = ok;
		// Glyphs laid out while preparing this frame are part of it.
		epoch = GuiRetainedFrameInvalidator.epoch();
	}

	public static void forget() {
		kept = false;
		level = null;
		player = null;
		skipped = false;
		skippedExtraction = null;
		DELTA.reset();
		POLICY.invalidate();
	}

	private static boolean current(Minecraft mc) {
		WindowRenderState window = mc.gameRenderer.gameRenderState().windowRenderState;
		return epoch == GuiRetainedFrameInvalidator.epoch() && level == mc.level && player == mc.player
			&& width == window.width && height == window.height && guiScale == window.guiScale
			&& hidden == mc.gui.hud.isHidden() && slot == mc.player.getInventory().getSelectedSlot()
			&& cameraType == mc.options.getCameraType() && scoping == mc.player.isScoping()
			&& playerList == mc.options.keyPlayerList.isDown()
			&& target == target(mc)
			&& (!projects || cameraStill(mc.gameRenderer.mainCamera()));
	}

	/** The crosshair is aimed every frame, and shows whether a full hit is ready for its target. */
	private static int target(Minecraft mc) {
		return mc.crosshairPickEntity != null ? mc.crosshairPickEntity.getId() : -1;
	}

	private static boolean cameraStill(Camera camera) {
		Vec3 at = camera.position();
		return at.x == camX && at.y == camY && at.z == camZ
			&& camera.yRot() == camYaw && camera.xRot() == camPitch && camera.getFov() == camFov;
	}

	private static void remember(Minecraft mc) {
		WindowRenderState window = mc.gameRenderer.gameRenderState().windowRenderState;
		level = mc.level;
		player = mc.player;
		width = window.width;
		height = window.height;
		guiScale = window.guiScale;
		hidden = mc.gui.hud.isHidden();
		slot = mc.player.getInventory().getSelectedSlot();
		cameraType = mc.options.getCameraType();
		scoping = mc.player.isScoping();
		playerList = mc.options.keyPlayerList.isDown();
		target = target(mc);
		Camera camera = mc.gameRenderer.mainCamera();
		Vec3 at = camera.position();
		camX = at.x;
		camY = at.y;
		camZ = at.z;
		camYaw = camera.yRot();
		camPitch = camera.xRot();
		camFov = camera.getFov();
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
