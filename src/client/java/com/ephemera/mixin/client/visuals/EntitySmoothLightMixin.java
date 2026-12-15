package com.ephemera.mixin.client.visuals;

import com.ephemera.core.visuals.EntityLightSmoothing;
import com.ephemera.render.culling.EntityOcclusionManager;
import com.ephemera.visuals.EntitySmoothLightAccess;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Zero-allocation temporal smoothing for entity packed light coordinates. Smooths block and sky
 * channels independently (~90 ms time constant) so mobs, dropped items, and first-person hands glide
 * through shadows and torchlight instead of popping on every block boundary.
 */
@Mixin(Entity.class)
public abstract class EntitySmoothLightMixin implements EntitySmoothLightAccess {
	// Render-thread 1-entry cache for exp(-dt / tau): all entities on the same frame share one dt.
	@Unique private static float ephemera$lastDtSec = -1.0f;
	@Unique private static float ephemera$lastAlpha;

	@Unique private float ephemera$smoothBlock = -1.0f;
	@Unique private float ephemera$smoothSky = -1.0f;
	@Unique private long ephemera$smoothLightNs;
	@Unique private double ephemera$smoothLightX;
	@Unique private double ephemera$smoothLightY;
	@Unique private double ephemera$smoothLightZ;
	@Unique private int ephemera$smoothLightLevelId;
	@Unique private int ephemera$smoothPacked;

	@Override
	public int ephemera$smoothLight(int targetPacked, long nowNs, double x, double y, double z, int levelId) {
		if (ephemera$smoothBlock >= 0.0f && levelId == ephemera$smoothLightLevelId) {
			if (nowNs == ephemera$smoothLightNs) {
				return ephemera$smoothPacked;
			}
			if (EntityOcclusionManager.isFramePaused()) {
				// Keep timestamp fresh across singleplayer pause so visualClockNs's 250 ms wall
				// fallback never causes a mid-transition light jump or snap while paused.
				ephemera$smoothLightNs = nowNs;
				return ephemera$smoothPacked;
			}
		}
		int targetBlock = LightCoordsUtil.smoothBlock(targetPacked);
		int targetSky = LightCoordsUtil.smoothSky(targetPacked);
		long elapsedNs = nowNs - ephemera$smoothLightNs;
		float dtSec = elapsedNs > 0L ? elapsedNs * 1.0e-9f : 0.0f;
		boolean snap = ephemera$smoothBlock < 0.0f
			|| (ephemera$smoothBlock == targetBlock && ephemera$smoothSky == targetSky)
			|| levelId != ephemera$smoothLightLevelId
			|| dtSec >= EntityLightSmoothing.MAX_DT_SECONDS;
		if (!snap) {
			double dx = x - ephemera$smoothLightX;
			double dy = y - ephemera$smoothLightY;
			double dz = z - ephemera$smoothLightZ;
			if (dx * dx + dy * dy + dz * dz > EntityLightSmoothing.MAX_TELEPORT_DIST_SQ) {
				snap = true;
			}
		}
		int packed;
		if (snap) {
			ephemera$smoothBlock = targetBlock;
			ephemera$smoothSky = targetSky;
			packed = targetPacked;
		} else {
			float alpha;
			if (dtSec == ephemera$lastDtSec) {
				alpha = ephemera$lastAlpha;
			} else {
				alpha = EntityLightSmoothing.alpha(dtSec);
				ephemera$lastDtSec = dtSec;
				ephemera$lastAlpha = alpha;
			}
			// Snap sudden large block-light jumps (e.g. catching fire or placing a torch right beside a mob).
			float nextBlock = Math.abs(targetBlock - ephemera$smoothBlock) >= EntityLightSmoothing.BLOCK_JUMP_SNAP
				? targetBlock
				: EntityLightSmoothing.stepWithAlpha(ephemera$smoothBlock, targetBlock, alpha);
			float nextSky = EntityLightSmoothing.stepWithAlpha(ephemera$smoothSky, targetSky, alpha);
			ephemera$smoothBlock = nextBlock;
			ephemera$smoothSky = nextSky;
			int b = Math.round(nextBlock);
			int s = Math.round(nextSky);
			packed = (b == targetBlock && s == targetSky) ? targetPacked : LightCoordsUtil.smoothPack(b, s);
		}
		ephemera$smoothLightNs = nowNs;
		ephemera$smoothLightX = x;
		ephemera$smoothLightY = y;
		ephemera$smoothLightZ = z;
		ephemera$smoothLightLevelId = levelId;
		ephemera$smoothPacked = packed;
		return packed;
	}
}
