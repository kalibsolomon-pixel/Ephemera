package com.ephemera.visuals;

import com.ephemera.core.visuals.DynamicLightGrid;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

import java.util.IdentityHashMap;

/**
 * Entity-space dynamic lights. Emitters (held light items, burning mobs, spectral arrows, glow
 * squids, dropped glow items) are gathered into a spatial grid at a configurable cadence and
 * folded into the light coords of entities, items, and first-person hands as they render.
 * Terrain lighting is never touched, so there are no chunk rebuilds.
 *
 * <p>Render-thread only.
 */
public final class DynamicLightTracker {
	private static final DynamicLightGrid GRID = new DynamicLightGrid(256);
	private static final IdentityHashMap<Item, Integer> ITEM_LIGHT_FALLBACK = new IdentityHashMap<>();
	private static final long MIN_REBUILD_NS = 1_000_000L;
	private static final double TRACK_RADIUS = 128.0;
	private static final double TRACK_RADIUS_SQ = TRACK_RADIUS * TRACK_RADIUS;
	private static final double CAM_MOVE_REBUILD_SQ = 64.0;

	private static ClientLevel lastLevel;
	private static long lastRebuildNs;
	private static boolean hasRebuilt;
	private static boolean lastUseCutoff;
	private static boolean lastUnderwater;
	private static double lastCamX;
	private static double lastCamY;
	private static double lastCamZ;
	private static int lastSelectedSlot = -1;
	private static Item lastMainHandItem;
	private static Item lastOffhandItem;
	private static boolean frameTicked;
	private static boolean frameActiveWithEmitters;

	private DynamicLightTracker() {}

	/** Refreshes dynamic light emitters at most once per configured interval; called once per frame. */
	public static void tickFrame(ClientLevel level, long nowNs) {
		frameTicked = true;
		if (level == null || !VisualsRuntime.dynamicLights()) {
			frameActiveWithEmitters = false;
			return;
		}
		refreshAt(level, nowNs);
		frameActiveWithEmitters = !GRID.isEmpty();
	}

	/** Returns {@code packedLight} raised to the dynamic light level at the entity, if brighter. */
	public static int apply(Entity entity, int packedLight) {
		if (frameTicked) {
			if (!frameActiveWithEmitters) {
				return packedLight;
			}
		} else {
			Minecraft mc = Minecraft.getInstance();
			ClientLevel level = mc.level;
			if (level == null || !VisualsRuntime.dynamicLights()) {
				return packedLight;
			}
			refreshAt(level, System.nanoTime());
			if (GRID.isEmpty()) {
				return packedLight;
			}
		}
		float lit = GRID.lightAt(entity.getX(), entity.getY() + entity.getBbHeight() * 0.5, entity.getZ());
		if (lit <= 0.0f) {
			return packedLight;
		}
		int dynamic = Math.min(240, Math.round(lit * 16.0f));
		if (dynamic <= LightCoordsUtil.smoothBlock(packedLight)) {
			return packedLight;
		}
		return LightCoordsUtil.smoothPack(dynamic, LightCoordsUtil.smoothSky(packedLight));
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
		lastUnderwater = false;
		lastCamX = 0.0;
		lastCamY = 0.0;
		lastCamZ = 0.0;
		lastSelectedSlot = -1;
		lastMainHandItem = null;
		lastOffhandItem = null;
		frameTicked = false;
		frameActiveWithEmitters = false;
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

		// Local hotbar scroll/swap can happen mid-tick via MouseHandler; check in O(1) so held
		// light changes reflect immediately while skipping full entity scans when swapping between
		// non-light items (e.g. sword/rod/pot/pearl in PvP).
		LocalPlayer player = mc.player;
		int selectedSlot = -1;
		Item mainItem = null;
		Item offItem = null;
		int heldLight = 0;
		boolean underwater = false;
		if (player != null) {
			selectedSlot = player.getInventory().getSelectedSlot();
			ItemStack main = player.getMainHandItem();
			ItemStack off = player.getOffhandItem();
			mainItem = (main == ItemStack.EMPTY || main.isEmpty()) ? null : main.getItem();
			offItem = (off == ItemStack.EMPTY || off.isEmpty()) ? null : off.getItem();
			// HeldWorldLightTracker parity: torches, lanterns, lava buckets and other water-unsafe
			// emitters go dark while the player is submerged, so hands do not glow underwater.
			underwater = player.isUnderWater();
			heldLight = Math.max(heldItemLight(mainItem, underwater), heldItemLight(offItem, underwater));
		}

		// Compare against the last rebuild's own extinguished values so submerging/emerging with a
		// torch triggers one rebuild now, but steady underwater frames do not rebuild every frame.
		int prevHeldLight = Math.max(heldItemLight(lastMainHandItem, lastUnderwater), heldItemLight(lastOffhandItem, lastUnderwater));
		boolean handChanged = (heldLight != prevHeldLight)
			|| (heldLight > 0 && (selectedSlot != lastSelectedSlot || mainItem != lastMainHandItem || offItem != lastOffhandItem));
		boolean levelOrCameraChanged = level != lastLevel || useCutoff != lastUseCutoff;
		if (!levelOrCameraChanged && useCutoff) {
			double dx = camX - lastCamX;
			double dy = camY - lastCamY;
			double dz = camZ - lastCamZ;
			if (dx * dx + dy * dy + dz * dz > CAM_MOVE_REBUILD_SQ) {
				levelOrCameraChanged = true;
			}
		}

		if (hasRebuilt && !levelOrCameraChanged && !handChanged) {
			long interval = Math.max(MIN_REBUILD_NS, VisualsRuntime.cfg().visualDynamicLightsUpdateIntervalMs * 1_000_000L);
			if (now - lastRebuildNs < interval) {
				return;
			}
		}

		lastLevel = level;
		lastRebuildNs = now;
		hasRebuilt = true;
		lastUseCutoff = useCutoff;
		lastUnderwater = underwater;
		lastCamX = camX;
		lastCamY = camY;
		lastCamZ = camZ;
		lastSelectedSlot = selectedSlot;
		lastMainHandItem = mainItem;
		lastOffhandItem = offItem;

		GRID.clear();
		for (Entity entity : level.entitiesForRendering()) {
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
			int emission = emission(entity);
			if (emission > 0) {
				GRID.addPrioritized(entity.getX(), entity.getY() + entity.getBbHeight() * 0.5, entity.getZ(), emission, distSq);
			}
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
		}
		if (entity instanceof ItemEntity dropped) {
			best = Math.max(best, itemLight(dropped.getItem()) - 1);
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

	/** Living-entity held light, extinguished underwater for the local player like hand tracking. */
	private static int heldEntityLight(LivingEntity living, ItemStack stack) {
		int level = itemLight(stack);
		LocalPlayer player = Minecraft.getInstance().player;
		if (level > 0 && player != null && living == player && player.isUnderWater()
			&& !isWaterSafeLight(stack.getItem())) {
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

	private static int itemLightForItem(Item item) {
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

	/** Held-item emission with the underwater extinguishing of water-unsafe emitters applied. */
	private static int heldItemLight(Item item, boolean underwater) {
		int level = itemLightForItem(item);
		if (level > 0 && underwater && !isWaterSafeLight(item)) {
			return 0;
		}
		return level;
	}

	private static boolean isWaterSafeLight(Item item) {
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
		if (item instanceof BlockItem blockItem) {
			return blockItem.getBlock().defaultBlockState().getLightEmission();
		}
		return 0;
	}
}
