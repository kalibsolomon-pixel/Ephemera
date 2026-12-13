package com.ephemera.visuals;

import com.ephemera.core.visuals.DynamicLightGrid;
import com.ephemera.core.visuals.HeldWorldLightMath;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import it.unimi.dsi.fastutil.ints.Int2FloatOpenHashMap;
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
	/** Per-entity smoothed light levels (0..15) so non-local emitters fade cleanly instead of popping. */
	private static Int2FloatOpenHashMap smoothedLevels = new Int2FloatOpenHashMap(64);
	private static Int2FloatOpenHashMap nextSmoothedLevels = new Int2FloatOpenHashMap(64);
	private static final int MAX_TRACKED_SMOOTHED = 512;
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
	private static boolean anyEmitterFading;
	/** The local player while it emits this frame (kept out of the grid), else null. */
	private static LocalPlayer localEmitter;
	private static int localEmission;
	/** Local player fire emission alone (12 if burning, else 0) so burning still lights even when held light is unified. */
	private static int localFireEmission;

	private DynamicLightTracker() {}

	/** Refreshes dynamic light emitters at most once per configured interval; called once per frame. */
	public static void tickFrame(ClientLevel level, long nowNs) {
		frameTicked = true;
		if (level == null || !VisualsRuntime.dynamicLights()) {
			frameActiveWithEmitters = false;
			return;
		}
		refreshAt(level, nowNs);
		frameActiveWithEmitters = !GRID.isEmpty() || localEmission > 0 || HeldWorldLightTracker.isEmitting();
	}

	/**
	 * Returns {@code packedLight} raised to the dynamic light level at the entity's render position
	 * for {@code partialTick}, if brighter.
	 */
	public static int apply(Entity entity, int packedLight, float partialTick) {
		if (!isReadyForSample()) {
			return packedLight;
		}
		double x = Mth.lerp(partialTick, entity.xOld, entity.getX());
		double y = Mth.lerp(partialTick, entity.yOld, entity.getY()) + entity.getBbHeight() * 0.5;
		double z = Mth.lerp(partialTick, entity.zOld, entity.getZ());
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
		return !GRID.isEmpty() || localEmission > 0 || HeldWorldLightTracker.isEmitting();
	}

	private static int samplePackedLight(double x, double y, double z, int packedLight, float partialTick) {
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
				double dx = x - Mth.lerp(partialTick, local.xOld, local.getX());
				double dy = y - (Mth.lerp(partialTick, local.yOld, local.getY()) + local.getBbHeight() * 0.5);
				double dz = z - Mth.lerp(partialTick, local.zOld, local.getZ());
				float fireLit = DynamicLightGrid.falloff(dx * dx + dy * dy + dz * dz, localFireEmission);
				int f = Math.min(240, Math.round(fireLit * 16.0f));
				if (f > dynamic240) {
					dynamic240 = f;
				}
			}
		} else {
			LocalPlayer local = localEmitter;
			if (local != null && localEmission > lit) {
				double dx = x - Mth.lerp(partialTick, local.xOld, local.getX());
				double dy = y - (Mth.lerp(partialTick, local.yOld, local.getY()) + local.getBbHeight() * 0.5);
				double dz = z - Mth.lerp(partialTick, local.zOld, local.getZ());
				float localLit = DynamicLightGrid.falloff(dx * dx + dy * dy + dz * dz, localEmission);
				int l = Math.min(240, Math.round(localLit * 16.0f));
				if (l > dynamic240) {
					dynamic240 = l;
				}
			}
		}
		if (dynamic240 <= LightCoordsUtil.smoothBlock(packedLight)) {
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
		localEmitter = null;
		localEmission = 0;
		localFireEmission = 0;
		smoothedLevels.clear();
		nextSmoothedLevels.clear();
		anyEmitterFading = false;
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
		localEmission = validPlayer ? emission(player) : 0;
		localFireEmission = validPlayer && !player.isSpectator() && player.isOnFire() ? 12 : 0;
		localEmitter = localEmission > 0 ? player : null;

		boolean levelOrCameraChanged = level != lastLevel || useCutoff != lastUseCutoff;
		if (!levelOrCameraChanged && useCutoff) {
			double dx = camX - lastCamX;
			double dy = camY - lastCamY;
			double dz = camZ - lastCamZ;
			if (dx * dx + dy * dy + dz * dz > CAM_MOVE_REBUILD_SQ) {
				levelOrCameraChanged = true;
			}
		}

		if (level != lastLevel) {
			smoothedLevels.clear();
			nextSmoothedLevels.clear();
			anyEmitterFading = false;
		}
		long interval = Math.max(MIN_REBUILD_NS, VisualsRuntime.cfg().visualDynamicLightsUpdateIntervalMs * 1_000_000L);
		// Synchronize to game ticks only when configured for default/faster refresh (<= 50 ms); slower user intervals stay respected.
		boolean ticked = EphemeraPacerRuntime.frameHadGameTick();
		boolean tickSync = interval <= 50_000_000L && ticked;
		if (hasRebuilt && !levelOrCameraChanged && !tickSync) {
			// While an emitter is actively mid-fade, refresh at ~60 Hz so transitions glide smoothly.
			if (now - lastRebuildNs < (anyEmitterFading ? Math.min(interval, 16_000_000L) : interval)) {
				// Partial ticks wrap to zero on a game tick. Refresh just the retained positions
				// so a slow discovery interval never replays the previous tick's movement.
				if (!ticked || refreshPositions(level)) return;
			}
		}

		float dtSec = hasRebuilt && lastRebuildNs != 0L
			? Math.max(0.0f, Math.min(0.5f, (now - lastRebuildNs) / 1_000_000_000.0f))
			: 1.0f;
		lastLevel = level;
		lastRebuildNs = now;
		hasRebuilt = true;
		lastUseCutoff = useCutoff;
		lastCamX = camX;
		lastCamY = camY;
		lastCamZ = camZ;

		GRID.clear();
		nextSmoothedLevels.clear();
		boolean hadSmoothed = !smoothedLevels.isEmpty();
		boolean stillFading = false;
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
			int targetEmission = emission(entity);
			int id = entity.getId();
			float prev = hadSmoothed ? smoothedLevels.getOrDefault(id, -1.0f) : -1.0f;
			if (targetEmission <= 0 && prev <= 0.001f) {
				continue;
			}
			float levelNow;
			boolean tracked = nextSmoothedLevels.size() < MAX_TRACKED_SMOOTHED;
			if (prev < 0.0f) {
				// First observation (e.g. world load, entering range, or beyond smooth tracking cap):
				// snap when untracked or after a long gap so stillFading cannot pin 60 Hz forever.
				levelNow = (!tracked || dtSec >= 0.5f) ? (float) targetEmission
					: HeldWorldLightMath.smoothLevel(0.0f, targetEmission, dtSec);
			} else {
				levelNow = HeldWorldLightMath.smoothLevel(prev, targetEmission, dtSec);
			}
			if (tracked && Math.abs(levelNow - targetEmission) > 0.001f) {
				stillFading = true;
			}
			if (levelNow > 0.001f) {
				if (tracked) {
					nextSmoothedLevels.put(id, levelNow);
				}
				updateEmitter(entity, -1, levelNow, distSq);
			}
		}
		anyEmitterFading = stillFading;
		Int2FloatOpenHashMap swap = smoothedLevels;
		smoothedLevels = nextSmoothedLevels;
		nextSmoothedLevels = swap;
		nextSmoothedLevels.clear();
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
