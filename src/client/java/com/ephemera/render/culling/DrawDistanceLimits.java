package com.ephemera.render.culling;

import com.ephemera.visuals.IrisCompatService;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.culling.DrawDistancePolicy;
import com.mojang.math.Transformation;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Avatar;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.decoration.BlockAttachedEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.joml.Matrix4f;
import org.joml.Vector3fc;

/**
 * Optional limits on how far away players, mobs, small objects, block entities, sign text, name tags
 * and particles are drawn. Off by default.
 *
 * <p>Whatever can hurt the player is never hidden: arrows, pearls, crystals, TNT and every other
 * entity without a category here, bosses, and anything glowing. Large objects stay visible for
 * longer than small ones. Render thread only.
 */
public final class DrawDistanceLimits {
	private static final DisplayTextBounds TEXT = new DisplayTextBounds();
	// A display's interpolation endpoints stay fixed until its render state
	// changes. Cache only their extent, never the camera-relative decision.
	private static final DisplayExtent[] EXTENTS = new DisplayExtent[256];

	static final class DisplayExtent {
		private Display.GenericInterpolator<Transformation> source;
		float reach, scale;
	}

	static DisplayExtent extent(int id, Display.GenericInterpolator<Transformation> transform) {
		int slot = id & (EXTENTS.length - 1);
		DisplayExtent result = EXTENTS[slot];
		if (result == null) EXTENTS[slot] = result = new DisplayExtent();
		if (result.source != transform) {
			Transformation from = transform.get(0f), to = transform.get(1f);
			result.reach = Math.max(from.translation().length(), to.translation().length());
			result.scale = Math.max(largest(from.scale()), largest(to.scale()));
			// Foreign interpolators may read mutable state even at fixed endpoints.
			result.source = transform.getClass().getNestHost() == Display.class ? transform : null;
		}
		return result;
	}

	private static boolean active;
	private static double camX, camY, camZ;
	private static int players, mobs, details, blockEntities;
	private static double particleX, particleY, particleZ;
	private static long particleTick = Long.MIN_VALUE;
	private static double signTextSq, nameTags, particlesSq = Double.POSITIVE_INFINITY;

	private DrawDistanceLimits() {}

	public static void beginFrame(EphemeraConfig cfg, double x, double y, double z) {
		if (active && !cfg.drawDistanceLimits) java.util.Arrays.fill(EXTENTS, null);
		active = cfg.drawDistanceLimits;
		camX = x;
		camY = y;
		camZ = z;
		if (!active) {
			particlesSq = Double.POSITIVE_INFINITY;
			return;
		}
		players = cfg.drawDistancePlayers;
		mobs = cfg.drawDistanceMobs;
		details = cfg.drawDistanceDetails;
		blockEntities = cfg.drawDistanceBlockEntities;
		nameTags = cfg.drawDistanceNameTags;
		signTextSq = (double) cfg.drawDistanceSignText * cfg.drawDistanceSignText;
		particlesSq = (double) cfg.drawDistanceParticles * cfg.drawDistanceParticles;
	}

	public static boolean hides(Entity entity) {
		if (!active) return false;
		int limit = limit(entity);
		if (limit == 0) return false;
		if (limit < players && carriesPlayer(entity)) limit = players;
		double dx = entity.getX() - camX, dy = entity.getY() - camY, dz = entity.getZ() - camZ;
		double distanceSq = dx * dx + dy * dy + dz * dz;
		// The size and glow lookups are only worth it for something about to be hidden.
		return distanceSq > (double) limit * limit
			&& (entity instanceof Display display ? hides(display, distanceSq, limit)
				: DrawDistancePolicy.hides(distanceSq, limit, size(entity)))
			// Also covers the outlines a spectator turns on.
			&& !Minecraft.getInstance().shouldEntityAppearGlowing(entity)
			&& !IrisCompatService.INSTANCE.renderingShadowPass();
	}

	/** Zero for everything that must always be drawn. */
	private static int limit(Entity entity) {
		if (entity instanceof LivingEntity) {
			if (entity instanceof Avatar) return players;
			return entity instanceof EnderDragon || entity instanceof WitherBoss
				// Its beam ends at the target.
				|| entity instanceof Guardian guardian && guardian.hasActiveAttackTarget() ? 0 : mobs;
		}
		return entity instanceof Display || entity instanceof ItemEntity || entity instanceof BlockAttachedEntity
			|| entity instanceof ExperienceOrb ? details : 0;
	}

	/** A horse with its rider, or the texts and cosmetics that ride on a player. */
	private static boolean carriesPlayer(Entity entity) {
		if (!entity.isPassenger() && !entity.isVehicle()) return false;
		Entity root = entity.getRootVehicle();
		if (root instanceof Avatar) return true;
		for (Entity passenger : root.getPassengers()) {
			if (passenger instanceof Avatar) return true;
		}
		return false;
	}

	/** A display can be drawn far from where it stands, and can be on its way to another size. */
	private static boolean hides(Display display, double distanceSq, int limit) {
		Display.RenderState state = display.renderState();
		if (state == null) return true;
		DisplayExtent extent = extent(display.getId(), state.transformation());
		double nearest = Math.sqrt(distanceSq) - extent.reach;
		float scale = extent.scale;
		if (nearest <= 0 || !DrawDistancePolicy.hides(nearest * nearest, limit, scale)) return false;
		if (!(display instanceof Display.TextDisplay text)) return true;
		// A leaderboard of many lines is one entity without a size.
		Display.TextDisplay.TextRenderState shown = text.textRenderState();
		if (shown == null) return true;
		TEXT.reach(shown.text(), shown.lineWidth(), scale);
		return DrawDistancePolicy.hides(nearest * nearest, limit, TEXT.height(scale));
	}

	private static float largest(Vector3fc scale) {
		return Math.max(Math.abs(scale.x()), Math.max(Math.abs(scale.y()), Math.abs(scale.z())));
	}

	/** Roughly how many blocks tall or wide it looks. */
	private static float size(Entity entity) {
		// Two blocks is a player, the size the distances are chosen for.
		return Math.max(entity.getBbWidth(), entity.getBbHeight()) * (entity instanceof LivingEntity ? .5f : 1f);
	}

	public static boolean hides(BlockEntity entity) {
		if (!active) return false;
		BlockPos at = entity.getBlockPos();
		double dx = at.getX() + .5 - camX, dy = at.getY() + .5 - camY, dz = at.getZ() + .5 - camZ;
		return dx * dx + dy * dy + dz * dz > (double) blockEntities * blockEntities
			&& !IrisCompatService.INSTANCE.renderingShadowPass();
	}

	/** {@code pose} is relative to the camera. */
	public static boolean hidesSignText(Matrix4f pose) {
		return active && pose.m30() * pose.m30() + pose.m31() * pose.m31() + pose.m32() * pose.m32() > signTextSq
			&& !IrisCompatService.INSTANCE.renderingShadowPass();
	}

	public static double nameTagDistance(double vanilla) {
		return active ? Math.min(vanilla, nameTags) : vanilla;
	}

	/** Particles are measured from where the camera was at the first frame of the tick. */
	static void holdParticleCamera(long tick) {
		if (tick == particleTick) return;
		particleTick = tick;
		particleX = camX;
		particleY = camY;
		particleZ = camZ;
	}

	static boolean hidesParticle(double x, double y, double z) {
		double dx = x - particleX, dy = y - particleY, dz = z - particleZ;
		return dx * dx + dy * dy + dz * dz > particlesSq;
	}

	/** Squared, and infinite while there is no limit. */
	public static double particleDistanceSq() {
		return particlesSq;
	}
}
