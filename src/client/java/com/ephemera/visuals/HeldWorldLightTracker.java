package com.ephemera.visuals;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.visuals.HeldWorldLightMath;
import com.ephemera.render.culling.EntityOcclusionManager;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Single interpolated held-item light source for Ephemera's optional terrain shader illumination.
 *
 * <p>Tracks only the local player's brighter held light source (main hand or offhand). The light
 * hangs off a smooth eye anchor (the render camera in first person, partial-tick position plus a
 * damped eye height in third person) and its hand offset is pulled in step by step against solid
 * blocks to limit wall leaking. Both the offset and the intensity glide with frame-rate-independent
 * damping, so hand switches, wall probes and crouching never snap. Always outputs zeros immediately
 * when disabled or standing down for shaders / competing mods.
 *
 * <p>Render-thread only.
 */
public final class HeldWorldLightTracker {
	private static final BlockPos.MutableBlockPos PROBE_POS = new BlockPos.MutableBlockPos();
	private static final double[] PROBE_OUT = new double[3];
	private static final HeldWorldLightMath.SolidProbe SOLID = HeldWorldLightTracker::isSolidWallBlock;

	private static ClientLevel probeLevel;
	private static long lastSampleNs;
	private static long sampledFrameId = Long.MIN_VALUE;
	private static float smoothedLevel;
	/** Damped offset of the light from the eye anchor; NaN until the first emitting frame. */
	private static double smoothedOffX = Double.NaN;
	private static double smoothedOffY;
	private static double smoothedOffZ;
	/** Damped third-person eye height; NaN when not yet seeded. */
	private static float smoothedEyeHeight = Float.NaN;
	/** Previous frame's world eye anchor, used to detect teleports/respawns for snapping. */
	private static double lastEyeX = Double.NaN;
	private static double lastEyeY;
	private static double lastEyeZ;
	/** Remembers which hand last held a light so fade-out stays in that hand after un-equipping. */
	private static boolean lastEmittingFromMainHand = true;
	private static double worldX;
	private static double worldY;
	private static double worldZ;
	private static float radius;
	private static float relX;
	private static float relY;
	private static float relZ;
	private static float invRadius;
	private static float blockLight240;

	private HeldWorldLightTracker() {}

	/** Updates the cached camera-relative held light for the active frame. */
	public static void sampleForFrame(Vec3 cameraPos, float partialTick) {
		sampleForFrame(cameraPos, partialTick, Long.MIN_VALUE);
	}

	/**
	 * Updates the cached camera-relative held light once per render frame (called during world
	 * extraction so entities, block entities, particles, and terrain read the exact same frame's
	 * light without 1-frame lag). Freezes damping cleanly while paused.
	 */
	public static void sampleForFrame(Vec3 cameraPos, float partialTick, long frameId) {
		if (cameraPos == null || !VisualsRuntime.heldWorldLight()) {
			clear();
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		ClientLevel level = mc.level;
		if (player == null || level == null || player.isSpectator()) {
			clear();
			return;
		}

		boolean underwater = player.isUnderWater();
		ItemStack main = player.getMainHandItem();
		ItemStack off = player.getOffhandItem();
		int mainEmission = heldEmission(main, underwater);
		int offEmission = heldEmission(off, underwater);
		int targetEmission = Math.max(mainEmission, offEmission);
		boolean fromMainHand;
		if (targetEmission > 0) {
			fromMainHand = mainEmission >= offEmission;
			lastEmittingFromMainHand = fromMainHand;
		} else {
			fromMainHand = lastEmittingFromMainHand;
		}

		long now = EphemeraPacerRuntime.visualClockNs(System.nanoTime());
		boolean paused = mc.isPaused();
		float dtSec = paused
			? 0.0f
			: (lastSampleNs == 0L ? 1.0f : Math.max(0.0f, (now - lastSampleNs) / 1_000_000_000.0f));
		lastSampleNs = now;
		sampledFrameId = frameId;
		smoothedLevel = HeldWorldLightMath.smoothLevel(smoothedLevel, targetEmission, dtSec);
		if (smoothedLevel <= 0.001f) {
			zeroOutput();
			smoothedOffX = Double.NaN;
			lastEyeX = Double.NaN;
			return;
		}

		// Eye anchor. First person uses the render camera itself (already partial-tick and crouch
		// smoothed); third person interpolates the feet and damps the eye height so crouching and
		// swimming glide instead of stepping.
		double ex;
		double ey;
		double ez;
		boolean firstPerson = mc.options.getCameraType().isFirstPerson() && mc.getCameraEntity() == player;
		if (firstPerson) {
			ex = cameraPos.x;
			ey = cameraPos.y;
			ez = cameraPos.z;
			smoothedEyeHeight = Float.NaN;
		} else {
			double px = player.getX();
			double py = player.getY();
			double pz = player.getZ();
			double dvx = px - player.xOld;
			double dvy = py - player.yOld;
			double dvz = pz - player.zOld;
			boolean playerTeleported = HeldWorldLightMath.shouldSnap(dvx, dvy, dvz);
			float eyeHeight = player.getEyeHeight();
			smoothedEyeHeight = (Float.isNaN(smoothedEyeHeight) || playerTeleported)
				? eyeHeight
				: smoothedEyeHeight + (eyeHeight - smoothedEyeHeight) * (float) HeldWorldLightMath.dampAlpha(dtSec, HeldWorldLightMath.POSITION_TAU_SECONDS);
			ex = playerTeleported ? px : player.xOld + dvx * partialTick;
			ey = (playerTeleported ? py : player.yOld + dvy * partialTick) + smoothedEyeHeight;
			ez = playerTeleported ? pz : player.zOld + dvz * partialTick;
		}
		boolean anchorSnapped = Double.isNaN(lastEyeX)
			|| HeldWorldLightMath.shouldSnap(ex - lastEyeX, ey - lastEyeY, ez - lastEyeZ);
		lastEyeX = ex;
		lastEyeY = ey;
		lastEyeZ = ez;

		// Subtle offset toward the illuminated hand, pulled toward the eye through 0.6 / 0.25 / 0
		// steps while the hand point is inside a solid block, so walking along walls glides.
		float yawRad = player.getViewYRot(partialTick) * Mth.DEG_TO_RAD;
		double fwdX = -Mth.sin(yawRad);
		double fwdZ = Mth.cos(yawRad);
		boolean rightSide = (player.getMainArm() == HumanoidArm.RIGHT) == fromMainHand;
		double sideX = handSideX(fwdX, fwdZ, rightSide);
		double sideZ = handSideZ(fwdX, fwdZ, rightSide);
		probeLevel = level;
		try {
			HeldWorldLightMath.probeWallSafe(ex, ey, ez,
				ex + fwdX * 0.28 + sideX * 0.22, ey - 0.24, ez + fwdZ * 0.28 + sideZ * 0.22, SOLID, PROBE_OUT);
			double targetOffX = PROBE_OUT[0] - ex;
			double targetOffY = PROBE_OUT[1] - ey;
			double targetOffZ = PROBE_OUT[2] - ez;
			if (Double.isNaN(smoothedOffX) || anchorSnapped) {
				smoothedOffX = targetOffX;
				smoothedOffY = targetOffY;
				smoothedOffZ = targetOffZ;
			} else {
				double alpha = HeldWorldLightMath.dampAlpha(dtSec, HeldWorldLightMath.POSITION_TAU_SECONDS);
				smoothedOffX += (targetOffX - smoothedOffX) * alpha;
				smoothedOffY += (targetOffY - smoothedOffY) * alpha;
				smoothedOffZ += (targetOffZ - smoothedOffZ) * alpha;
				if (HeldWorldLightMath.dampedOriginBlocked(PROBE_OUT,
						ex + smoothedOffX, ey + smoothedOffY, ez + smoothedOffZ, SOLID)) {
					smoothedOffX = targetOffX;
					smoothedOffY = targetOffY;
					smoothedOffZ = targetOffZ;
				}
			}
		} finally {
			probeLevel = null;
		}

		EphemeraConfig cfg = VisualsRuntime.cfg();
		float effRadius = HeldWorldLightMath.effectiveRadius(smoothedLevel, cfg.visualHeldWorldLightRadius);
		float light240 = HeldWorldLightMath.blockLight240(smoothedLevel, cfg.visualHeldWorldLightStrength);
		if (effRadius <= 0.001f || light240 <= 0.001f) {
			zeroOutput();
			return;
		}

		double wx = ex + smoothedOffX;
		double wy = ey + smoothedOffY;
		double wz = ez + smoothedOffZ;
		worldX = wx;
		worldY = wy;
		worldZ = wz;
		radius = effRadius;
		relX = (float) (wx - cameraPos.x);
		relY = (float) (wy - cameraPos.y);
		relZ = (float) (wz - cameraPos.z);
		invRadius = 1.0f / effRadius;
		blockLight240 = light240;
	}

	public static double worldX() { return worldX; }
	public static double worldY() { return worldY; }
	public static double worldZ() { return worldZ; }
	public static float radius() { return radius; }
	public static float relX() { return relX; }
	public static float relY() { return relY; }
	public static float relZ() { return relZ; }
	public static float invRadius() { return invRadius; }
	public static float blockLight240() { return blockLight240; }
	public static boolean isEmitting() { return blockLight240 > 0.001f; }
	/** True once {@link #sampleForFrame} has populated state for the active world. */
	public static boolean hasSampled() { return lastSampleNs != 0L; }

	/**
	 * X component of the unit vector pointing toward the lit hand. Minecraft's player-right is
	 * {@code (-fwdZ, fwdX)}: facing South (yaw 0, fwd {@code (0, +1)}) the right hand is West {@code (-1, 0)}.
	 */
	static double handSideX(double fwdX, double fwdZ, boolean rightSide) {
		return -fwdZ * (rightSide ? 1.0 : -1.0);
	}

	/** Z component of {@link #handSideX}'s hand vector. */
	static double handSideZ(double fwdX, double fwdZ, boolean rightSide) {
		return fwdX * (rightSide ? 1.0 : -1.0);
	}

	/**
	 * Ensures uniform upload sees up-to-date camera-relative coordinates for the active frame without
	 * double-stepping damping when {@link #sampleForFrame(Vec3, float, long)} already ran during
	 * extraction. Clears stale state immediately when held world light is disabled.
	 */
	public static void syncForUniform(Vec3 cameraPos, float partialTick) {
		if (cameraPos == null || !VisualsRuntime.heldWorldLight()) {
			clear();
			return;
		}
		long curFrame = EntityOcclusionManager.currentFrameId();
		if (sampledFrameId != curFrame || !hasSampled()) {
			sampleForFrame(cameraPos, partialTick, curFrame);
			return;
		}
		if (isEmitting()) {
			relX = (float) (worldX - cameraPos.x);
			relY = (float) (worldY - cameraPos.y);
			relZ = (float) (worldZ - cameraPos.z);
		}
	}

	public static void clear() {
		zeroOutput();
		smoothedLevel = 0.0f;
		lastSampleNs = 0L;
		sampledFrameId = Long.MIN_VALUE;
		smoothedOffX = Double.NaN;
		smoothedEyeHeight = Float.NaN;
		lastEyeX = Double.NaN;
		lastEmittingFromMainHand = true;
		probeLevel = null;
	}

	private static void zeroOutput() {
		worldX = 0.0;
		worldY = 0.0;
		worldZ = 0.0;
		radius = 0.0f;
		relX = 0.0f;
		relY = 0.0f;
		relZ = 0.0f;
		invRadius = 0.0f;
		blockLight240 = 0.0f;
	}

	private static int heldEmission(ItemStack stack, boolean underwater) {
		int emission = DynamicLightTracker.itemLight(stack);
		if (emission <= 0) {
			return 0;
		}
		if (underwater && !DynamicLightTracker.isWaterSafeLight(stack.getItem())) {
			return 0;
		}
		return emission;
	}

	private static boolean isSolidWallBlock(double x, double y, double z) {
		PROBE_POS.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
		BlockState state = probeLevel.getBlockState(PROBE_POS);
		return !state.isAir() && state.isSolidRender();
	}
}
