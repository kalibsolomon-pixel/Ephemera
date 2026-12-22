package com.ephemera.visuals;

import com.ephemera.core.visuals.DynamicLightFades;
import com.ephemera.core.visuals.DynamicLightGrid;
import com.ephemera.core.visuals.HeldWorldLightMath;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.IdentityHashMap;

/**
 * Entity-space dynamic lights. Emitters (held light items, burning mobs, spectral arrows, glow
 * squids, dropped / framed / displayed glow items, falling light blocks, primed TNT, ...) are
 * gathered into a spatial grid at a configurable cadence and folded into the light coords of
 * entities, items, and first-person hands as they render. The local player's own light is kept
 * out of the grid and re-evaluated every frame at its partial-tick position, and receivers are
 * sampled at their partial-tick positions too, so nothing steps at the 20 Hz tick rate. Terrain
 * lighting is never touched, so there are no chunk rebuilds.
 *
 * <p>Render-thread only.
 */
public final class DynamicLightTracker {
	private static final int[] emitterIds = new int[256];
	private static final DynamicLightGrid GRID = new DynamicLightGrid(emitterIds.length);
	private static final DynamicLightFades FADES = new DynamicLightFades(emitterIds.length);
	private static final IdentityHashMap<Item, Integer> ITEM_LIGHT_FALLBACK = new IdentityHashMap<>();
	private static final long MIN_REBUILD_NS = 1_000_000L;
	private static final double TRACK_RADIUS = 128.0;
	private static final double TRACK_RADIUS_SQ = TRACK_RADIUS * TRACK_RADIUS;
	// 32-block camera-shift trigger (still 4x inside TRACK_RADIUS = 128) prevents rapid lunges
	// from triggering off-cadence full entity scans every few frames.
	private static final double CAM_MOVE_REBUILD_SQ = 1024.0;
	/** Per-tick entity displacements larger than this (teleport/respawn) snap instead of interpolating. */
	private static final double MAX_INTERP_STEP_SQ = 16.0;
	/**
	 * {@code getCarriedBlock()} on the enderman class, which is {@code EnderMan} on 26.2 and
	 * {@code Enderman} on 26.3; resolved by name once per class (null when absent).
	 */
	private static final ClassValue<MethodHandle> CARRIED_BLOCK = new ClassValue<>() {
		@Override
		protected MethodHandle computeValue(Class<?> type) {
			try {
				return MethodHandles.publicLookup().findVirtual(type, "getCarriedBlock", MethodType.methodType(BlockState.class));
			} catch (ReflectiveOperationException | RuntimeException e) {
				return null;
			}
		}
	};

	private static ClientLevel lastLevel;
	private static long lastRebuildNs;
	private static boolean hasRebuilt;
	private static boolean lastUseCutoff;
	private static double lastCamX;
	private static double lastCamY;
	private static double lastCamZ;
	private static boolean frameTicked;
	private static boolean frameActiveWithEmitters;
	private static boolean frameHasGridEmitters;
	private static boolean frameHasLocalOrHeld;
	/** The local player while it emits this frame (kept out of the grid), else null. */
	private static LocalPlayer localEmitter;
	private static float localSmoothedEmission;
	private static long localLastSampleNs;
	/** Local player fire emission alone (12 if burning, else 0) so burning still lights even when held light is unified. */
	private static int localFireEmission;
	/** Bumped whenever the set, motion or bounds of active lights may have changed; see {@link #epoch()}. */
	private static long epoch = 1L;
	private static boolean rebuiltThisFrame;
	private static float lastHeldRadiusBound = -1.0f;

	private DynamicLightTracker() {}

	/** Refreshes dynamic light emitters at most once per configured interval; called once per frame. */
	public static void tickFrame(ClientLevel level, long nowNs) {
		frameTicked = true;
		boolean wasActive = frameActiveWithEmitters;
		boolean hadGrid = frameHasGridEmitters;
		boolean hadLocal = frameHasLocalOrHeld;
		rebuiltThisFrame = false;
		if (level == null || !VisualsRuntime.dynamicLights()) {
			frameActiveWithEmitters = false;
			frameHasGridEmitters = false;
			frameHasLocalOrHeld = false;
			if (wasActive) {
				epoch++;
			}
			return;
		}
		refreshAt(level, nowNs);
		boolean hasGrid = !GRID.isEmpty();
		boolean hasLocalOrHeld = localSmoothedEmission > 0.001f || localFireEmission > 0
			|| (VisualsRuntime.heldWorldLight() && HeldWorldLightTracker.isEmitting());
		frameHasGridEmitters = hasGrid;
		frameHasLocalOrHeld = hasLocalOrHeld;
		frameActiveWithEmitters = hasGrid || hasLocalOrHeld;
		float heldBound = heldRadiusBound();
		if (rebuiltThisFrame || hasGrid != hadGrid || hasLocalOrHeld != hadLocal
				|| (hasLocalOrHeld && EphemeraPacerRuntime.frameHadGameTick())
				|| heldBound != lastHeldRadiusBound) {
			epoch++;
			lastHeldRadiusBound = heldBound;
		}
	}

	/**
	 * Changes whenever {@link #mightAffectSegment} could start answering {@code true} for a segment
	 * it answered {@code false} for: lights appearing or disappearing, a rescan or per-tick position
	 * refresh, or the local player moving to a new tick. Between changes, emitters only move along
	 * the per-tick motion and fade within the levels those bounds already cover.
	 */
	public static long epoch() {
		return epoch;
	}

	/**
	 * Conservative test whether a dynamic light could raise the light of a point on the segment
	 * {@code (xo, yo, zo) -> (x, y, z)} at any partial tick until {@link #epoch()} next changes.
	 * {@code false} means {@link #applyAt} returns its input unchanged everywhere on the segment.
	 * Allocation-free; render thread only.
	 */
	public static boolean mightAffectSegment(double xo, double yo, double zo, double x, double y, double z) {
		if (!frameTicked) {
			return VisualsRuntime.dynamicLights();
		}
		if (!frameActiveWithEmitters) {
			return false;
		}
		if (frameHasGridEmitters && GRID.mayReachSegment(xo, yo, zo, x, y, z)) {
			return true;
		}
		return frameHasLocalOrHeld && localMayReachSegment(xo, yo, zo, x, y, z);
	}

	/**
	 * Bounds the local player's own light and the held world light over the current tick: both
	 * stay within the player's per-tick motion box (plus eye height and the hand offset), and
	 * neither reaches farther than the strongest level either can fade up to.
	 */
	private static boolean localMayReachSegment(double xo, double yo, double zo, double x, double y, double z) {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null) {
			return true;
		}
		double reach = Math.max(DynamicLightGrid.MAX_LEVEL, lastHeldRadiusBound) + 1.0;
		double height = Math.max(player.getBbHeight(), player.getEyeHeight()) + 0.5;
		double px0 = player.xOld, px1 = player.getX();
		double py0 = player.yOld, py1 = player.getY();
		double pz0 = player.zOld, pz1 = player.getZ();
		return Math.max(px0, px1) + reach > Math.min(xo, x) && Math.min(px0, px1) - reach < Math.max(xo, x)
			&& Math.max(py0, py1) + height + reach > Math.min(yo, y) && Math.min(py0, py1) - reach < Math.max(yo, y)
			&& Math.max(pz0, pz1) + reach > Math.min(zo, z) && Math.min(pz0, pz1) - reach < Math.max(zo, z);
	}

	private static float heldRadiusBound() {
		if (!VisualsRuntime.heldWorldLight()) {
			return 0.0f;
		}
		return Math.max(HeldWorldLightTracker.radius(),
			HeldWorldLightMath.effectiveRadius(DynamicLightGrid.MAX_LEVEL, VisualsRuntime.cfg().visualHeldWorldLightRadius));
	}

	/**
	 * Returns {@code packedLight} raised to the dynamic light level at the entity's render position
	 * for {@code partialTick}, if brighter.
	 */
	public static int apply(Entity entity, int packedLight, float partialTick) {
		if (!isReadyForSample()) {
			return packedLight;
		}
		double vx = entity.getX() - entity.xOld;
		double vy = entity.getY() - entity.yOld;
		double vz = entity.getZ() - entity.zOld;
		boolean snap = vx * vx + vy * vy + vz * vz > MAX_INTERP_STEP_SQ;
		double x = snap ? entity.getX() : entity.xOld + vx * partialTick;
		double y = (snap ? entity.getY() : entity.yOld + vy * partialTick) + entity.getBbHeight() * 0.5;
		double z = snap ? entity.getZ() : entity.zOld + vz * partialTick;
		return samplePackedLight(x, y, z, packedLight, partialTick);
	}

	/**
	 * Returns {@code packedLight} raised to the dynamic/held light level at a world point
	 * (such as a block entity center), if brighter. Allocation-free fast exit when no emitters are active.
	 */
	public static int applyAt(double x, double y, double z, int packedLight, float partialTick) {
		if (!isReadyForSample()) {
			return packedLight;
		}
		return samplePackedLight(x, y, z, packedLight, partialTick);
	}

	/** Fast check whether any dynamic or held light emitter is active on the current frame. */
	public static boolean hasActiveEmitters() {
		return frameTicked ? frameActiveWithEmitters : VisualsRuntime.dynamicLights();
	}

	private static boolean isReadyForSample() {
		if (frameTicked) {
			return frameActiveWithEmitters;
		}
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc.level;
		if (level == null || !VisualsRuntime.dynamicLights()) {
			return false;
		}
		refreshAt(level, System.nanoTime());
		return hasEmitters();
	}

	private static boolean hasEmitters() {
		// The global uniform skips sampling while disabled. Ignore the previous
		// sample in that case and avoid loading the optional terrain probe.
		return !GRID.isEmpty() || localSmoothedEmission > 0.001f || localFireEmission > 0
			|| (VisualsRuntime.heldWorldLight() && HeldWorldLightTracker.isEmitting());
	}

	private static int samplePackedLight(double x, double y, double z, int packedLight, float partialTick) {
		int currentBlock240 = LightCoordsUtil.smoothBlock(packedLight);
		if (currentBlock240 >= 240) {
			return packedLight;
		}
		if (frameTicked && !frameHasLocalOrHeld) {
			if (!frameHasGridEmitters) {
				return packedLight;
			}
			float lit = GRID.lightAt(x, y, z, partialTick);
			if (lit <= 0.0f) {
				return packedLight;
			}
			int dynamic240 = Math.min(240, Math.round(lit * 16.0f));
			if (dynamic240 <= currentBlock240) {
				return packedLight;
			}
			return LightCoordsUtil.smoothPack(dynamic240, LightCoordsUtil.smoothSky(packedLight));
		}
		float lit = GRID.isEmpty() ? 0.0f : GRID.lightAt(x, y, z, partialTick);
		int dynamic240 = lit > 0.0f ? Math.min(240, Math.round(lit * 16.0f)) : 0;

		// Unify local player held light with terrain HeldWorldLightTracker when active and sampled
		// so mobs, first-person hands, block entities, and terrain share one smooth radius, strength, and fade.
		boolean unifiedHeld = VisualsRuntime.heldWorldLight() && HeldWorldLightTracker.hasSampled();
		if (unifiedHeld) {
			if (HeldWorldLightTracker.isEmitting()) {
				float r = HeldWorldLightTracker.radius();
				double dx = x - HeldWorldLightTracker.worldX();
				double dy = y - HeldWorldLightTracker.worldY();
				double dz = z - HeldWorldLightTracker.worldZ();
				double d2 = dx * dx + dy * dy + dz * dz;
				if (d2 < (double) r * r) {
					float held240 = HeldWorldLightMath.evaluateLight240(
						(float) Math.sqrt(d2), r, HeldWorldLightTracker.blockLight240());
					int h = Math.min(240, Math.round(held240));
					if (h > dynamic240) {
						dynamic240 = h;
					}
				}
			}
			// If the local player is burning, fire still lights nearby entities/block entities.
			LocalPlayer local = localEmitter;
			if (local != null && localFireEmission > 0) {
				double vx = local.getX() - local.xOld;
				double vy = local.getY() - local.yOld;
				double vz = local.getZ() - local.zOld;
				boolean snap = vx * vx + vy * vy + vz * vz > MAX_INTERP_STEP_SQ;
				double lx = snap ? local.getX() : local.xOld + vx * partialTick;
				double ly = (snap ? local.getY() : local.yOld + vy * partialTick) + local.getBbHeight() * 0.5;
				double lz = snap ? local.getZ() : local.zOld + vz * partialTick;
				double dx = x - lx;
				double dy = y - ly;
				double dz = z - lz;
				float fireLit = DynamicLightGrid.falloff(dx * dx + dy * dy + dz * dz, localFireEmission);
				int f = Math.min(240, Math.round(fireLit * 16.0f));
				if (f > dynamic240) {
					dynamic240 = f;
				}
			}
		} else {
			LocalPlayer local = localEmitter;
			if (local != null && localSmoothedEmission > lit) {
				double vx = local.getX() - local.xOld;
				double vy = local.getY() - local.yOld;
				double vz = local.getZ() - local.zOld;
				boolean snap = vx * vx + vy * vy + vz * vz > MAX_INTERP_STEP_SQ;
				double lx = snap ? local.getX() : local.xOld + vx * partialTick;
				double ly = (snap ? local.getY() : local.yOld + vy * partialTick) + local.getBbHeight() * 0.5;
				double lz = snap ? local.getZ() : local.zOld + vz * partialTick;
				double dx = x - lx;
				double dy = y - ly;
				double dz = z - lz;
				float localLit = DynamicLightGrid.falloff(dx * dx + dy * dy + dz * dz, localSmoothedEmission);
				int l = Math.min(240, Math.round(localLit * 16.0f));
				if (l > dynamic240) {
					dynamic240 = l;
				}
			}
		}
		if (dynamic240 <= currentBlock240) {
			return packedLight;
		}
		return LightCoordsUtil.smoothPack(dynamic240, LightCoordsUtil.smoothSky(packedLight));
	}

	public static int emitterCount() {
		return GRID.size();
	}

	/** Releases the pinned level/item references and spatial grid on world unload. */
	public static void clear() {
		lastLevel = null;
		lastRebuildNs = 0L;
		hasRebuilt = false;
		lastUseCutoff = false;
		lastCamX = 0.0;
		lastCamY = 0.0;
		lastCamZ = 0.0;
		frameTicked = false;
		frameActiveWithEmitters = false;
		frameHasGridEmitters = false;
		frameHasLocalOrHeld = false;
		localEmitter = null;
		localSmoothedEmission = 0.0f;
		localLastSampleNs = 0L;
		localFireEmission = 0;
		rebuiltThisFrame = false;
		lastHeldRadiusBound = -1.0f;
		epoch++;
		FADES.clear();
		GRID.clear();
	}

	private static void refreshAt(ClientLevel level, long now) {
		Minecraft mc = Minecraft.getInstance();
		net.minecraft.client.Camera camera = mc.gameRenderer.mainCamera();
		boolean useCutoff = camera.isInitialized();
		double camX = 0.0;
		double camY = 0.0;
		double camZ = 0.0;
		if (useCutoff) {
			Vec3 cam = camera.position();
			camX = cam.x;
			camY = cam.y;
			camZ = cam.z;
		}

		// The local player's own light (hotbar swaps, submerging, catching fire) is re-evaluated
		// every frame in O(1) and kept out of the grid, so it never waits for a rebuild and follows
		// the player at render rate instead of stepping with the cadence.
		LocalPlayer player = mc.player;
		boolean validPlayer = player != null && player.level() == level;
		int targetLocal = validPlayer ? emission(player) : 0;
		localFireEmission = validPlayer && !player.isSpectator() && player.isOnFire() ? 12 : 0;
		boolean newLevel = level != lastLevel;
		if (!validPlayer || newLevel) {
			localSmoothedEmission = targetLocal;
			localLastSampleNs = now;
		} else {
			float dtSec = localLastSampleNs == 0L ? 1.0f : Math.max(0.0f, (now - localLastSampleNs) / 1_000_000_000.0f);
			localLastSampleNs = now;
			localSmoothedEmission = HeldWorldLightMath.smoothLevel(localSmoothedEmission, targetLocal, dtSec);
		}
		localEmitter = validPlayer && (localSmoothedEmission > 0.001f || localFireEmission > 0) ? player : null;
		boolean levelOrCameraChanged = newLevel || useCutoff != lastUseCutoff;
		if (!levelOrCameraChanged && useCutoff) {
			double dx = camX - lastCamX;
			double dy = camY - lastCamY;
			double dz = camZ - lastCamZ;
			if (dx * dx + dy * dy + dz * dz > CAM_MOVE_REBUILD_SQ) {
				levelOrCameraChanged = true;
			}
		}

		if (newLevel) FADES.clear();
		long interval = Math.max(MIN_REBUILD_NS, VisualsRuntime.cfg().visualDynamicLightsUpdateIntervalMs * 1_000_000L);
		boolean ticked = EphemeraPacerRuntime.frameHadGameTick();
		boolean tickSync = interval <= 50_000_000L && ticked;
		long elapsed = now - lastRebuildNs;
		if (hasRebuilt && !levelOrCameraChanged && !tickSync && elapsed < interval) {
			// Partial ticks wrap on a game tick. Keep retained positions current
			// even when the user chose a longer discovery interval.
			if (!ticked || refreshPositions(level)) {
				if (ticked) {
					rebuiltThisFrame = true;
				}
				FADES.sample(GRID, elapsed * 1.0e-9f);
				return;
			}
		}

		rebuiltThisFrame = true;
		FADES.beginScan(hasRebuilt && !newLevel ? Math.max(0L, elapsed) * 1.0e-9f : 1.0f);
		lastLevel = level;
		lastRebuildNs = now;
		hasRebuilt = true;
		lastUseCutoff = useCutoff;
		lastCamX = camX;
		lastCamY = camY;
		lastCamZ = camZ;

		GRID.clear();

		for (Entity entity : level.entitiesForRendering()) {
			if (entity == player) {
				continue;
			}
			double distSq = 0.0;
			if (useCutoff) {
				double dx = entity.getX() - camX;
				double dy = entity.getY() - camY;
				double dz = entity.getZ() - camZ;
				distSq = dx * dx + dy * dy + dz * dz;
				if (distSq > TRACK_RADIUS_SQ) {
					continue;
				}
			}
			float peak = FADES.track(entity.getId(), emission(entity));
			if (peak > 0.001f) updateEmitter(entity, -1, peak, distSq);
		}
		FADES.bind(GRID, emitterIds);
	}

	private static boolean refreshPositions(ClientLevel level) {
		for (int i = 0; i < GRID.size(); i++) {
			Entity source = level.getEntity(emitterIds[i]);
			if (source == null || source.isRemoved()) return false;
			updateEmitter(source, i, 0.0f, 0.0);
		}
		return true;
	}

	private static void updateEmitter(Entity entity, int slot, float level, double distSq) {
		double x = entity.xOld;
		double y = entity.yOld;
		double z = entity.zOld;
		double vx = entity.getX() - x;
		double vy = entity.getY() - y;
		double vz = entity.getZ() - z;
		if (vx * vx + vy * vy + vz * vz > MAX_INTERP_STEP_SQ) {
			x = entity.getX();
			y = entity.getY();
			z = entity.getZ();
			vx = vy = vz = 0.0;
		}
		y += entity.getBbHeight() * 0.5;
		if (slot >= 0) {
			GRID.updateMotion(slot, x, y, z, vx, vy, vz);
		} else {
			int retained = GRID.insert(x, y, z, vx, vy, vz, level, distSq);
			if (retained >= 0) emitterIds[retained] = entity.getId();
		}
	}

	private static int emission(Entity entity) {
		if (entity.isSpectator()) {
			return 0;
		}
		int best = entity.isOnFire() ? 12 : 0;
		EntityType<?> type = entity.getType();
		if (type == EntityTypes.SPECTRAL_ARROW) {
			best = Math.max(best, 8);
		} else if (type == EntityTypes.GLOW_SQUID) {
			best = Math.max(best, 10);
		} else if (type == EntityTypes.BLAZE) {
			best = Math.max(best, 12);
		} else if (type == EntityTypes.MAGMA_CUBE) {
			best = Math.max(best, 8);
		} else if (type == EntityTypes.FIREBALL || type == EntityTypes.SMALL_FIREBALL) {
			best = Math.max(best, 13);
		} else if (type == EntityTypes.LIGHTNING_BOLT) {
			return 15;
		} else if (type == EntityTypes.WITHER_SKULL || type == EntityTypes.DRAGON_FIREBALL) {
			best = Math.max(best, 12);
		} else if (type == EntityTypes.END_CRYSTAL || type == EntityTypes.TNT) {
			best = Math.max(best, 10);
		} else if (type == EntityTypes.ENDERMAN) {
			best = Math.max(best, carriedBlockLight(entity));
		}
		if (entity instanceof ItemEntity dropped) {
			best = Math.max(best, itemLight(dropped.getItem()) - 1);
		} else if (entity instanceof ItemFrame frame) {
			// Covers GlowItemFrame too; a glow frame itself glows faintly even when empty.
			int framed = itemLight(frame.getItem()) - 1;
			best = Math.max(best, type == EntityTypes.GLOW_ITEM_FRAME ? Math.max(framed, itemLightForItem(Items.GLOW_ITEM_FRAME)) : framed);
		} else if (entity instanceof FallingBlockEntity falling) {
			best = Math.max(best, falling.getBlockState().getLightEmission());
		} else if (entity instanceof Display.BlockDisplay display) {
			Display.BlockDisplay.BlockRenderState rs = display.blockRenderState();
			if (rs != null && rs.blockState() != null) {
				best = Math.max(best, rs.blockState().getLightEmission());
			}
		} else if (entity instanceof Display.ItemDisplay display) {
			Display.ItemDisplay.ItemRenderState rs = display.itemRenderState();
			if (rs != null) {
				best = Math.max(best, itemLight(rs.itemStack()) - 1);
			}
		} else if (entity instanceof LivingEntity living) {
			int main = heldEntityLight(living, living.getMainHandItem());
			if (main > best) {
				best = main;
			}
			int off = heldEntityLight(living, living.getOffhandItem());
			if (off > best) {
				best = off;
			}
		}
		return best;
	}

	private static int carriedBlockLight(Entity enderman) {
		MethodHandle getter = CARRIED_BLOCK.get(enderman.getClass());
		if (getter == null) {
			return 0;
		}
		try {
			BlockState carried = (BlockState) getter.invoke(enderman);
			return carried == null ? 0 : carried.getLightEmission();
		} catch (Throwable t) {
			return 0;
		}
	}

	/** Living-entity held light, extinguished underwater for non-waterproof light sources. */
	private static int heldEntityLight(LivingEntity living, ItemStack stack) {
		int level = itemLight(stack);
		if (level > 0 && living.isUnderWater() && !isWaterSafeLight(stack.getItem())) {
			return 0;
		}
		return level;
	}

	static int itemLight(ItemStack stack) {
		if (stack == ItemStack.EMPTY || stack.isEmpty()) {
			return 0;
		}
		return itemLightForItem(stack.getItem());
	}

	static int itemLightForItem(Item item) {
		if (item == null) {
			return 0;
		}
		if (item instanceof ItemDynamicLightAccess access) {
			int cached = access.ephemera$getDynamicLight();
			if (cached >= 0) {
				return cached;
			}
			int level = computeItemLight(item);
			access.ephemera$setDynamicLight(level);
			return level;
		}
		Integer cached = ITEM_LIGHT_FALLBACK.get(item);
		if (cached != null) {
			return cached;
		}
		int level = computeItemLight(item);
		ITEM_LIGHT_FALLBACK.put(item, level);
		return level;
	}

	/**
	 * Light items that keep glowing underwater; everything else (torches, lanterns, lava buckets)
	 * is extinguished while the player is submerged. Shared with {@link HeldWorldLightTracker}.
	 */
	static boolean isWaterSafeLight(Item item) {
		return item == Items.SEA_LANTERN
			|| item == Items.GLOWSTONE
			|| item == Items.SHROOMLIGHT
			|| item == Items.JACK_O_LANTERN
			|| item == Items.CONDUIT
			|| item == Items.OCHRE_FROGLIGHT
			|| item == Items.VERDANT_FROGLIGHT
			|| item == Items.PEARLESCENT_FROGLIGHT
			|| item == Items.MAGMA_BLOCK
			|| item == Items.BEACON
			|| item == Items.END_ROD
			|| item == Items.GLOW_BERRIES
			|| item == Items.GLOW_LICHEN
			|| item == Items.SEA_PICKLE
			|| item == Items.AMETHYST_CLUSTER
			|| item == Items.CRYING_OBSIDIAN
			|| item == Items.ENCHANTING_TABLE
			|| item == Items.ENDER_CHEST;
	}

	private static int computeItemLight(Item item) {
		if (item == Items.LAVA_BUCKET) {
			return 15;
		}
		if (item == Items.BLAZE_ROD) {
			return 10;
		}
		if (item == Items.GLOWSTONE_DUST || item == Items.BLAZE_POWDER || item == Items.GLOW_INK_SAC
			|| item == Items.SPECTRAL_ARROW) {
			return 8;
		}
		if (item == Items.GLOW_ITEM_FRAME) {
			return 5;
		}
		// Their default block states emit nothing (no berries / no faces), unlike the placed blocks.
		if (item == Items.GLOW_BERRIES) {
			return 14;
		}
		if (item == Items.GLOW_LICHEN) {
			return 7;
		}
		if (item instanceof BlockItem blockItem) {
			return blockItem.getBlock().defaultBlockState().getLightEmission();
		}
		return 0;
	}
}
