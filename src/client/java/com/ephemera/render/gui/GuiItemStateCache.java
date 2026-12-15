package com.ephemera.render.gui;

import net.minecraft.client.renderer.item.TrackingItemStackRenderState;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;

import java.util.Arrays;

/**
 * Reuses the resolved GUI render state of an item stack across frames.
 * <p>
 * {@code ItemModelResolver.updateForTopItem} rebuilds an identical model description for every static HUD
 * or inventory stack on every frame. Only models known to be tick-invariant survive a texture tick.
 * All hits require the same level, owner, seed, stack count and component patch. Model reloads and
 * world unloads clear the table. A stack that its owner is currently using is never cached,
 * so charge, pull and use animations resolve every frame. Compasses are never cached either: their needle
 * follows the owner's per-frame view rotation, so a tick-scoped entry would step it at 20 Hz.
 * <p>
 * Lookups allocate nothing and copy nothing: the table is 2-way set-associative by stack identity (the
 * creative inventory's ~75 stacks produce ~5-6 birthday-paradox collision pairs per frame at 1-way
 * 512 slots, evicting each other in a cycle), the item of a stack cannot change, and component changes are
 * detected through {@link GuiPatchSnapshot} (a reference comparison against a copy-on-write-armed patch).
 * Reusing the same state instance also keeps its model identity key (and the key's cached hash) alive
 * across frames.
 */
public final class GuiItemStateCache {
	private static final int SETS = 1024;
	private static final int SET_MASK = SETS - 1;
	private static final int WAYS = 2;

	private static final Entry[] TABLE = new Entry[SETS * WAYS];
	/** Sentinel {@code validTick} for tick-invariant cuboid item models that stay valid until stack/reload changes. */
	private static final long TICK_INVARIANT = -1L;
	/** Alternate victims when both ways of a set are live. */
	private static long storeCount;

	private GuiItemStateCache() {}

	/**
	 * Mixes stack identity, owner, level, and seed so the same {@link ItemStack} drawn simultaneously
	 * by the HUD hotbar (seed=1..9), an open inventory/chest screen (seed=x+y*w), and a HUD overlay
	 * mod (owner=null, seed=0) maps to distinct cache sets instead of thrashing one slot every frame.
	 */
	private static int setFor(ItemStack stack, Level level, LivingEntity owner, int seed) {
		int h = System.identityHashCode(stack) ^ (seed * 0x9E3779B9)
			^ (System.identityHashCode(owner) * 0x85EBCA6B)
			^ (System.identityHashCode(level) * 31);
		h ^= (h >>> 16);
		return h & SET_MASK;
	}

	public static TrackingItemStackRenderState find(ItemStack stack, Level level, LivingEntity owner, int seed) {
		long tick = GuiItemBakingManager.textureTicks();
		int set = setFor(stack, level, owner, seed);
		Entry entry = TABLE[set];
		if (entry == null || !matches(entry, stack, level, owner, seed, tick)) {
			entry = TABLE[SETS + set];
			if (entry == null || !matches(entry, stack, level, owner, seed, tick)) {
				return null;
			}
		}
		if (!(stack.getComponents() instanceof GuiPatchSnapshot components)
			|| components.ephemera$patchToken() != entry.patch
			|| isBeingUsed(owner, stack)) {
			return null;
		}
		return entry.state;
	}

	private static boolean matches(Entry entry, ItemStack stack, Level level, LivingEntity owner, int seed, long tick) {
		return (entry.validTick == TICK_INVARIANT || entry.validTick == tick)
			&& entry.stack == stack && entry.level == level && entry.owner == owner
			&& entry.seed == seed && entry.count == stack.getCount();
	}

	private static boolean sameSlotKey(Entry entry, ItemStack stack, Level level, LivingEntity owner, int seed) {
		return entry.stack == stack && entry.level == level && entry.owner == owner && entry.seed == seed;
	}

	public static void store(ItemStack stack, Level level, LivingEntity owner, int seed, TrackingItemStackRenderState state) {
		store(stack, level, owner, seed, state, false);
	}

	public static void store(ItemStack stack, Level level, LivingEntity owner, int seed,
			TrackingItemStackRenderState state, boolean tickInvariant) {
		if (!(stack.getComponents() instanceof GuiPatchSnapshot components) || isBeingUsed(owner, stack)
			|| tracksViewRotation(stack)) {
			return;
		}
		long tick = GuiItemBakingManager.textureTicks();
		long validTick = tickInvariant ? TICK_INVARIANT : tick;
		Entry entry = new Entry(stack, level, owner, seed, stack.getCount(), components.ephemera$armPatchToken(), validTick, state);
		int set = setFor(stack, level, owner, seed);
		Entry w0 = TABLE[set];
		Entry w1 = TABLE[SETS + set];
		int way;
		if (w0 == null || sameSlotKey(w0, stack, level, owner, seed) || (w0.validTick != TICK_INVARIANT && w0.validTick != tick)) {
			way = 0;
		} else if (w1 == null || sameSlotKey(w1, stack, level, owner, seed) || (w1.validTick != TICK_INVARIANT && w1.validTick != tick)) {
			way = 1;
		} else {
			// Both ways occupied by live entries: flip-flop the victim so cycling stacks each keep one way warm.
			way = ((int) (storeCount++ & 1L)) == 0 ? 1 : 0;
		}
		TABLE[way * SETS + set] = entry;
	}

	public static void clear() {
		Arrays.fill(TABLE, null);
	}

	/** Use animations (bow draw, eating, shield raise) advance with the owner, not with the stack. */
	private static boolean isBeingUsed(LivingEntity owner, ItemStack stack) {
		return owner != null && owner.isUsingItem() && owner.getUseItem().getItem() == stack.getItem();
	}

	/** Compass-angle models (compass, recovery and lodestone compasses) resolve against the live camera yaw. */
	private static boolean tracksViewRotation(ItemStack stack) {
		Item item = stack.getItem();
		if (item == Items.COMPASS || item == Items.RECOVERY_COMPASS) {
			return true;
		}
		if (stack.getComponents() instanceof GuiPatchSnapshot snap) {
			return snap.ephemera$hasLodestoneTracker();
		}
		return stack.has(DataComponents.LODESTONE_TRACKER);
	}

	private record Entry(ItemStack stack, Level level, LivingEntity owner, int seed, int count, Object patch,
						 long validTick, TrackingItemStackRenderState state) {}
}
