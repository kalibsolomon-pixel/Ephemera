package com.ephemera.render.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.mojang.blaze3d.systems.RenderSystem;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.renderer.blockentity.state.BedRenderState;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.blockentity.state.ChestRenderState;
import net.minecraft.client.renderer.entity.state.ArmedEntityRenderState;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.BlockDisplayEntityRenderState;
import net.minecraft.client.renderer.entity.state.ItemDisplayEntityRenderState;
import net.minecraft.client.renderer.entity.state.ChickenRenderState;
import net.minecraft.client.renderer.entity.state.CowRenderState;
import net.minecraft.client.renderer.entity.state.CreeperRenderState;
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.HumanoidRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.entity.state.PigRenderState;
import net.minecraft.client.renderer.entity.state.SheepRenderState;
import net.minecraft.client.renderer.entity.state.SquidRenderState;
import net.minecraft.client.renderer.entity.state.TextDisplayEntityRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

/**
 * Render-thread frame-scoped pool for strictly allowlisted, reflection-verified vanilla
 * {@link EntityRenderState} and {@link BlockEntityRenderState} subclasses.
 *
 * <p>Eliminates ~35–40% of Render-thread heap allocations in entity/chest-heavy scenes
 * ({@code dense_world_crowd}: ~140–160 MB / 5 s) while guaranteeing zero cross-frame aliasing or
 * stale mod fields:
 * <ul>
 *   <li>Only borrows during {@code LevelExtractor} world extraction (GUI / PiP renderers never
 *       touch the pool).</li>
 *   <li>Staged right before {@code LevelRenderer.submitFeatures} clears the frame lists, and only
 *       reset + returned to the pool on the NEXT frame's {@code LevelRenderState.reset()} after
 *       {@code FeatureRenderDispatcher} has finished consuming them.</li>
 *   <li>Verifies every allowlisted class hierarchy via reflection once: if any foreign mod mixin
 *       injects an unrecognized instance field, pooling for that class fails closed.</li>
 *   <li>Explicitly resets every vanilla field to its exact constructor default plus Fabric API's
 *       {@code clearExtraData()}.</li>
 * </ul>
 */
public final class RenderStatePool {
	public interface BlockEntityStateResetAccess {
		void ephemera$setBlockState(BlockState state);
	}

	public interface EntityStatePoolOwnership {
		/** This state came from a renderer that {@link #resolveEntityPoolSlot} accepted. */
		void ephemera$allowPooling();

		boolean ephemera$claimForRenderStatePool();
	}

	public static final int SLOT_PIG = 0;
	public static final int SLOT_SQUID = 1;
	public static final int SLOT_COW = 2;
	public static final int SLOT_SHEEP = 3;
	public static final int SLOT_CHICKEN = 4;
	public static final int SLOT_CREEPER = 5;
	public static final int SLOT_LIVING = 6;
	public static final int SLOT_TEXT_DISPLAY = 7;
	public static final int SLOT_AVATAR = 8;
	public static final int SLOT_BLOCK_DISPLAY = 9;
	public static final int SLOT_ITEM_DISPLAY = 10;
	private static final int ENTITY_SLOT_COUNT = 11;

	public static final int BE_SLOT_CHEST = 0;
	public static final int BE_SLOT_BED = 1;
	private static final int BE_SLOT_COUNT = 2;

	private static final int MAX_PER_ENTITY_SLOT = 1024;
	private static final int MAX_STAGED_ENTITIES = 2048;
	private static final int MAX_PER_BE_SLOT = 512;
	private static final int MAX_STAGED_BES = 1024;

	private static final int FULL_BRIGHT_LIGHT = 15728880;

	private static final Set<String> ENTITY_BASE_FIELDS = Set.of(
		"entityType", "x", "y", "z", "ageInTicks",
		"boundingBoxWidth", "boundingBoxHeight", "eyeHeight", "distanceToCameraSq",
		"isInvisible", "isDiscrete", "displayFireAnimation", "lightCoords", "outlineColor",
		"passengerOffset", "nameTag", "scoreText", "nameTagAttachment", "leashStates",
		"shadowRadius", "shadowPieces"
	);
	private static final Set<String> DISPLAY_BASE_FIELDS = Set.of(
		"renderState", "interpolationProgress", "entityYRot", "entityXRot", "cameraYRot", "cameraXRot"
	);
	private static final Set<String> TEXT_DISPLAY_FIELDS = Set.of("textRenderState", "cachedInfo");
	private static final Set<String> BLOCK_DISPLAY_FIELDS = Set.of("blockModel");
	private static final Set<String> ITEM_DISPLAY_FIELDS = Set.of("item");
	private static final Set<String> LIVING_BASE_FIELDS = Set.of(
		"bodyRot", "yRot", "xRot", "deathTime", "walkAnimationPos", "walkAnimationSpeed",
		"scale", "ageScale", "ticksSinceKineticHitFeedback",
		"isUpsideDown", "isFullyFrozen", "isBaby", "isInWater", "isAutoSpinAttack",
		"hasRedOverlay", "isInvisibleToPlayer", "bedOrientation", "pose",
		"headItem", "wornHeadAnimationPos", "wornHeadType", "wornHeadProfile"
	);
	private static final Set<String> ARMED_FIELDS = Set.of(
		"mainArm", "attackArm", "rightArmPose", "rightHandItemState", "rightHandItemStack",
		"leftArmPose", "leftHandItemState", "leftHandItemStack",
		"swingAnimationType", "attackTime", "currentSwing", "swingAnimation"
	);
	private static final Set<String> HUMANOID_FIELDS = Set.of(
		"swimAmount", "speedValue", "maxCrossbowChargeDuration", "ticksUsingItem", "useItemHand",
		"isCrouching", "isFallFlying", "isVisuallySwimming", "isPassenger", "isUsingItem",
		"elytraRotX", "elytraRotY", "elytraRotZ",
		"headEquipment", "chestEquipment", "legsEquipment", "feetEquipment"
	);
	/** Aurora's sampled pose: its extraction hook sets the weight of a reused one to 0 first. */
	private static final String AURORA_POSE = "aurora$sample";
	private static final Set<String> AVATAR_FIELDS = Set.of(
		"skin", "capeFlap", "capeLean", "capeLean2", "arrowCount", "stingerCount", "isSpectator",
		"showHat", "showJacket", "showLeftPants", "showRightPants", "showLeftSleeve", "showRightSleeve",
		"showCape", "fallFlyingTimeInTicks", "shouldApplyFlyingYRot", "flyingYRot",
		"parrotOnLeftShoulder", "parrotOnRightShoulder", "id", "showExtraEars", "heldOnHead", AURORA_POSE
	);
	private static final Set<String> PIG_FIELDS = Set.of("saddle", "variant");
	private static final Set<String> SQUID_FIELDS = Set.of("tentacleAngle", "xBodyRot", "zBodyRot");
	private static final Set<String> COW_FIELDS = Set.of("variant");
	private static final Set<String> SHEEP_FIELDS = Set.of(
		"headEatPositionScale", "headEatAngleScale", "isSheared", "woolColor", "isJebSheep"
	);
	private static final Set<String> CHICKEN_FIELDS = Set.of("flap", "flapSpeed", "variant");
	private static final Set<String> CREEPER_FIELDS = Set.of("swelling", "isPowered");

	private static final Set<String> BE_BASE_FIELDS = Set.of(
		"blockPos", "blockState", "blockEntityType", "lightCoords", "breakProgress"
	);
	private static final Set<String> CHEST_FIELDS = Set.of("type", "open", "facing", "material");
	private static final Set<String> BED_FIELDS = Set.of("color", "facing", "part");

	private static final EntityRenderState[][] ENTITY_POOLS = new EntityRenderState[ENTITY_SLOT_COUNT][MAX_PER_ENTITY_SLOT];
	private static final int[] ENTITY_POOL_COUNTS = new int[ENTITY_SLOT_COUNT];
	private static final EntityRenderState[] STAGED_ENTITIES = new EntityRenderState[MAX_STAGED_ENTITIES];
	private static final byte[] STAGED_ENTITY_SLOTS = new byte[MAX_STAGED_ENTITIES];
	private static int stagedEntityCount;

	private static final BlockEntityRenderState[][] BE_POOLS = new BlockEntityRenderState[BE_SLOT_COUNT][MAX_PER_BE_SLOT];
	private static final int[] BE_POOL_COUNTS = new int[BE_SLOT_COUNT];
	private static final BlockEntityRenderState[] STAGED_BES = new BlockEntityRenderState[MAX_STAGED_BES];
	private static final byte[] STAGED_BE_SLOTS = new byte[MAX_STAGED_BES];
	private static int stagedBeCount;

	// 0 = unchecked, 1 = verified clean, -1 = rejected (foreign fields/mixins)
	private static final byte[] ENTITY_SLOT_VERIFIED = new byte[ENTITY_SLOT_COUNT];
	private static final byte[] BE_SLOT_VERIFIED = new byte[BE_SLOT_COUNT];

	private static volatile Thread renderThread;
	private static boolean entityExtractActive;
	private static boolean blockEntityExtractActive;
	/** Whether the state being extracted came from a renderer that no other mod changed. */
	private static boolean ownExtraction;

	private RenderStatePool() {}

	public static boolean isRenderThread() {
		Thread cur = Thread.currentThread();
		if (cur == renderThread) {
			return true;
		}
		if (renderThread == null && RenderSystem.isOnRenderThread()) {
			renderThread = cur;
			return true;
		}
		return false;
	}

	public static void beginEntityExtract() {
		if (isRenderThread()) {
			entityExtractActive = true;
		}
	}

	public static void endEntityExtract() {
		entityExtractActive = false;
	}

	public static void beginBlockEntityExtract() {
		if (isRenderThread()) {
			blockEntityExtractActive = true;
		}
	}

	public static void endBlockEntityExtract() {
		blockEntityExtractActive = false;
	}

	public static void endAllExtract() {
		entityExtractActive = false;
		blockEntityExtractActive = false;
	}

	public static boolean isEntityExtractActive() {
		return entityExtractActive && isRenderThread() && EphemeraCommon.config().entityRendererDirectCache;
	}

	public static boolean isBlockEntityExtractActive() {
		return blockEntityExtractActive && isRenderThread() && EphemeraCommon.config().blockEntityRendererDirectCache;
	}

	/**
	 * Resolves and validates the pool slot for a concrete vanilla {@code EntityRenderer} +
	 * {@code EntityRenderState} pair, returning {@code -1} if either class has foreign mixins/fields
	 * or is not in the verified allowlist.
	 */
	public static byte resolveEntityPoolSlot(Class<?> rendererClass, Class<?> stateClass) {
		if (rendererClass == null || stateClass == null
			|| !rendererClass.getName().startsWith("net.minecraft.")) {
			return -1;
		}
		int slot = entitySlotForClass(stateClass);
		if (slot < 0 || ClientMixinIntrospection.hasForeignMixins(rendererClass)) {
			return -1;
		}
		return isEntitySlotClean(slot, stateClass) ? (byte) slot : -1;
	}

	/**
	 * Resolves and validates the pool slot for a concrete vanilla {@code BlockEntityRenderer} +
	 * {@code BlockEntityRenderState} pair, returning {@code -1} if not verified clean.
	 */
	public static byte resolveBlockEntityPoolSlot(Class<?> rendererClass, Class<?> stateClass) {
		if (rendererClass == null || stateClass == null
			|| !rendererClass.getName().startsWith("net.minecraft.")) {
			return -1;
		}
		int slot = blockEntitySlotForClass(stateClass);
		if (slot < 0 || ClientMixinIntrospection.hasForeignMixins(rendererClass)) {
			return -1;
		}
		return isBlockEntitySlotClean(slot, stateClass) ? (byte) slot : -1;
	}

	public static EntityRenderState borrowEntity(int slot) {
		if (slot < 0 || slot >= ENTITY_SLOT_COUNT || !isEntityExtractActive()) {
			return null;
		}
		int c = ENTITY_POOL_COUNTS[slot];
		if (c <= 0) {
			return null;
		}
		EntityRenderState[] bucket = ENTITY_POOLS[slot];
		EntityRenderState state = bucket[--c];
		bucket[c] = null;
		ENTITY_POOL_COUNTS[slot] = c;
		return state;
	}

	public static BlockEntityRenderState borrowBlockEntity(int slot) {
		if (slot < 0 || slot >= BE_SLOT_COUNT || !isBlockEntityExtractActive()) {
			return null;
		}
		int c = BE_POOL_COUNTS[slot];
		if (c <= 0) {
			return null;
		}
		BlockEntityRenderState[] bucket = BE_POOLS[slot];
		BlockEntityRenderState state = bucket[--c];
		bucket[c] = null;
		BE_POOL_COUNTS[slot] = c;
		return state;
	}

	/**
	 * Stages extracted entity states before {@code LevelRenderer.submitFeatures} clears
	 * {@code levelRenderState.entityRenderStates}. Accepted states claim their {@code shadowPieces}
	 * list so {@link ShadowPiecesListPool} leaves it attached; unaccepted states fall through to
	 * {@link ShadowPiecesListPool} for shadow-list recycling.
	 */
	public static void stageEntities(List<EntityRenderState> states) {
		int n = states.size();
		if (n == 0 || !isRenderThread()) {
			return;
		}
		boolean poolOn = EphemeraCommon.config().entityRendererDirectCache;
		for (int i = 0; i < n; i++) {
			EntityRenderState state = states.get(i);
			if (state == null) {
				continue;
			}
			boolean claimed = false;
			if (poolOn && stagedEntityCount < MAX_STAGED_ENTITIES) {
				int slot = entitySlotForClass(state.getClass());
				if (slot >= 0 && ENTITY_SLOT_VERIFIED[slot] == 1
					&& state.shadowPieces instanceof ArrayList<?>
					&& state instanceof EntityStatePoolOwnership own
					&& own.ephemera$claimForRenderStatePool()) {
					int idx = stagedEntityCount++;
					STAGED_ENTITIES[idx] = state;
					STAGED_ENTITY_SLOTS[idx] = (byte) slot;
					claimed = true;
				}
			}
			if (!claimed && state instanceof ShadowPiecesListPool.Releasable releasable) {
				ShadowPiecesListPool.stageOne(releasable);
			}
		}
	}

	/** Stages extracted block-entity states before {@code LevelRenderer.submitFeatures} clears the list. */
	public static void stageBlockEntities(List<BlockEntityRenderState> states) {
		int n = states.size();
		if (n == 0 || !isRenderThread() || !EphemeraCommon.config().blockEntityRendererDirectCache) {
			return;
		}
		for (int i = 0; i < n && stagedBeCount < MAX_STAGED_BES; i++) {
			BlockEntityRenderState state = states.get(i);
			if (state != null) stage(state);
		}
	}

	/** For a state that never reached the frame's list. Reusable from the next frame on, like the others. */
	public static void stageBlockEntity(BlockEntityRenderState state) {
		if (stagedBeCount < MAX_STAGED_BES && isRenderThread() && EphemeraCommon.config().blockEntityRendererDirectCache) stage(state);
	}

	private static void stage(BlockEntityRenderState state) {
		int slot = blockEntitySlotForClass(state.getClass());
		if (slot >= 0 && BE_SLOT_VERIFIED[slot] == 1
			&& state instanceof BlockEntityStateResetAccess) {
			int idx = stagedBeCount++;
			STAGED_BES[idx] = state;
			STAGED_BE_SLOTS[idx] = (byte) slot;
		}
	}

	/**
	 * Resets all fields of every staged state from the previous frame and returns them to their
	 * per-class pools. Called from {@code LevelRenderState.reset()} after feature rendering finished.
	 */
	public static void releaseStaged() {
		if (!isRenderThread()) {
			return;
		}
		int en = stagedEntityCount;
		if (en > 0) {
			stagedEntityCount = 0;
			for (int i = 0; i < en; i++) {
				EntityRenderState state = STAGED_ENTITIES[i];
				STAGED_ENTITIES[i] = null;
				if (state == null) {
					continue;
				}
				int slot = STAGED_ENTITY_SLOTS[i];
				resetEntityState(slot, state);
				int cur = ENTITY_POOL_COUNTS[slot];
				if (cur < MAX_PER_ENTITY_SLOT) {
					ENTITY_POOLS[slot][cur] = state;
					ENTITY_POOL_COUNTS[slot] = cur + 1;
				}
			}
		}
		int bn = stagedBeCount;
		if (bn > 0) {
			stagedBeCount = 0;
			for (int i = 0; i < bn; i++) {
				BlockEntityRenderState state = STAGED_BES[i];
				STAGED_BES[i] = null;
				if (state == null) {
					continue;
				}
				int slot = STAGED_BE_SLOTS[i];
				resetBlockEntityState(slot, state);
				int cur = BE_POOL_COUNTS[slot];
				if (cur < MAX_PER_BE_SLOT) {
					BE_POOLS[slot][cur] = state;
					BE_POOL_COUNTS[slot] = cur + 1;
				}
			}
		}
	}

	/** Drops all pooled and staged references on world unload or resource reload. */
	public static void clear() {
		entityExtractActive = false;
		blockEntityExtractActive = false;
		if (!isRenderThread()) {
			return;
		}
		if (stagedEntityCount > 0) {
			Arrays.fill(STAGED_ENTITIES, 0, stagedEntityCount, null);
			stagedEntityCount = 0;
		}
		for (int s = 0; s < ENTITY_SLOT_COUNT; s++) {
			int c = ENTITY_POOL_COUNTS[s];
			if (c > 0) {
				Arrays.fill(ENTITY_POOLS[s], 0, c, null);
				ENTITY_POOL_COUNTS[s] = 0;
			}
		}
		if (stagedBeCount > 0) {
			Arrays.fill(STAGED_BES, 0, stagedBeCount, null);
			stagedBeCount = 0;
		}
		for (int s = 0; s < BE_SLOT_COUNT; s++) {
			int c = BE_POOL_COUNTS[s];
			if (c > 0) {
				Arrays.fill(BE_POOLS[s], 0, c, null);
				BE_POOL_COUNTS[s] = 0;
			}
		}
	}

	static int entitySlotForClass(Class<?> cls) {
		if (cls == TextDisplayEntityRenderState.class) return SLOT_TEXT_DISPLAY;
		if (cls == BlockDisplayEntityRenderState.class) return SLOT_BLOCK_DISPLAY;
		if (cls == ItemDisplayEntityRenderState.class) return SLOT_ITEM_DISPLAY;
		if (cls == PigRenderState.class) return SLOT_PIG;
		if (cls == SquidRenderState.class) return SLOT_SQUID;
		if (cls == CowRenderState.class) return SLOT_COW;
		if (cls == SheepRenderState.class) return SLOT_SHEEP;
		if (cls == ChickenRenderState.class) return SLOT_CHICKEN;
		if (cls == CreeperRenderState.class) return SLOT_CREEPER;
		if (cls == LivingEntityRenderState.class) return SLOT_LIVING;
		if (cls == AvatarRenderState.class) return SLOT_AVATAR;
		return -1;
	}

	static int blockEntitySlotForClass(Class<?> cls) {
		if (cls == ChestRenderState.class) return BE_SLOT_CHEST;
		if (cls == BedRenderState.class) return BE_SLOT_BED;
		return -1;
	}

	static boolean isEntitySlotClean(int slot, Class<?> cls) {
		byte v = ENTITY_SLOT_VERIFIED[slot];
		if (v != 0) {
			return v > 0;
		}
		boolean ok = verifyHierarchyFields(cls);
		ENTITY_SLOT_VERIFIED[slot] = (byte) (ok ? 1 : -1);
		return ok;
	}

	static boolean isBlockEntitySlotClean(int slot, Class<?> cls) {
		byte v = BE_SLOT_VERIFIED[slot];
		if (v != 0) {
			return v > 0;
		}
		boolean ok = verifyHierarchyFields(cls);
		BE_SLOT_VERIFIED[slot] = (byte) (ok ? 1 : -1);
		return ok;
	}

	static boolean verifyHierarchyFields(Class<?> leafClass) {
		for (Class<?> c = leafClass; c != null && c != Object.class; c = c.getSuperclass()) {
			Set<String> allowed = allowedFieldsFor(c);
			if (allowed == null) {
				return false;
			}
			for (Field f : c.getDeclaredFields()) {
				int mods = f.getModifiers();
				if (Modifier.isStatic(mods) || f.isSynthetic()) {
					continue;
				}
				String name = f.getName();
				if (allowed.contains(name)) {
					continue;
				}
				if (name.startsWith("ephemera$")) {
					continue;
				}
				if ((c == EntityRenderState.class || c == BlockEntityRenderState.class)
					&& java.util.Map.class.isAssignableFrom(f.getType())
					&& ("renderStateData".equals(name) || name.endsWith("$renderStateData") || name.startsWith("fabric_"))) {
					continue;
				}
				return false;
			}
		}
		return true;
	}

	private static Set<String> allowedFieldsFor(Class<?> c) {
		if (c == EntityRenderState.class) return ENTITY_BASE_FIELDS;
		if (c == LivingEntityRenderState.class) return LIVING_BASE_FIELDS;
		if (c == DisplayEntityRenderState.class) return DISPLAY_BASE_FIELDS;
		if (c == TextDisplayEntityRenderState.class) return TEXT_DISPLAY_FIELDS;
		if (c == BlockDisplayEntityRenderState.class) return BLOCK_DISPLAY_FIELDS;
		if (c == ItemDisplayEntityRenderState.class) return ITEM_DISPLAY_FIELDS;
		if (c == ArmedEntityRenderState.class) return ARMED_FIELDS;
		if (c == HumanoidRenderState.class) return HUMANOID_FIELDS;
		if (c == AvatarRenderState.class) return AVATAR_FIELDS;
		if (c == PigRenderState.class) return PIG_FIELDS;
		if (c == SquidRenderState.class) return SQUID_FIELDS;
		if (c == CowRenderState.class) return COW_FIELDS;
		if (c == SheepRenderState.class) return SHEEP_FIELDS;
		if (c == ChickenRenderState.class) return CHICKEN_FIELDS;
		if (c == CreeperRenderState.class) return CREEPER_FIELDS;
		if (c == BlockEntityRenderState.class) return BE_BASE_FIELDS;
		if (c == ChestRenderState.class) return CHEST_FIELDS;
		if (c == BedRenderState.class) return BED_FIELDS;
		return null;
	}

	static void resetEntityState(int slot, EntityRenderState state) {
		resetEntityBase(state);
		if (slot == SLOT_TEXT_DISPLAY) {
			resetTextDisplay((TextDisplayEntityRenderState) state);
			return;
		}
		if (slot == SLOT_BLOCK_DISPLAY) {
			BlockDisplayEntityRenderState s = (BlockDisplayEntityRenderState) state;
			resetDisplayBase(s);
			s.blockModel.clear();
			clearFabricExtraData(s.blockModel);
			return;
		}
		if (slot == SLOT_ITEM_DISPLAY) {
			ItemDisplayEntityRenderState s = (ItemDisplayEntityRenderState) state;
			resetDisplayBase(s);
			clearItem(s.item);
			clearFabricExtraData(s.item);
			return;
		}
		resetLivingBase((LivingEntityRenderState) state);
		switch (slot) {
			case SLOT_PIG -> {
				PigRenderState s = (PigRenderState) state;
				s.saddle = ItemStack.EMPTY;
				s.variant = null;
			}
			case SLOT_SQUID -> {
				SquidRenderState s = (SquidRenderState) state;
				s.tentacleAngle = 0.0f;
				s.xBodyRot = 0.0f;
				s.zBodyRot = 0.0f;
			}
			case SLOT_COW -> ((CowRenderState) state).variant = null;
			case SLOT_SHEEP -> {
				SheepRenderState s = (SheepRenderState) state;
				s.headEatPositionScale = 0.0f;
				s.headEatAngleScale = 0.0f;
				s.isSheared = false;
				s.woolColor = DyeColor.WHITE;
				s.isJebSheep = false;
			}
			case SLOT_CHICKEN -> {
				ChickenRenderState s = (ChickenRenderState) state;
				s.flap = 0.0f;
				s.flapSpeed = 0.0f;
				s.variant = null;
			}
			case SLOT_CREEPER -> {
				CreeperRenderState s = (CreeperRenderState) state;
				s.swelling = 0.0f;
				s.isPowered = false;
			}
			case SLOT_AVATAR -> resetAvatar((AvatarRenderState) state);
			case SLOT_LIVING -> {
				// Already reset by resetLivingBase.
			}
			default -> throw new IllegalArgumentException("Unknown entity pool slot: " + slot);
		}
	}

	private static void resetAvatar(AvatarRenderState s) {
		s.mainArm = HumanoidArm.RIGHT;
		SwingStateReset.reset(s);
		s.rightArmPose = s.leftArmPose = HumanoidModel.ArmPose.EMPTY;
		clearItem(s.rightHandItemState);
		clearItem(s.leftHandItemState);
		s.rightHandItemStack = s.leftHandItemStack = ItemStack.EMPTY;

		s.swimAmount = 0.0f;
		s.speedValue = 1.0f;
		s.maxCrossbowChargeDuration = 0;
		s.ticksUsingItem = 0.0f;
		s.useItemHand = InteractionHand.MAIN_HAND;
		s.isCrouching = s.isFallFlying = s.isVisuallySwimming = s.isPassenger = s.isUsingItem = false;
		s.elytraRotX = s.elytraRotY = s.elytraRotZ = 0.0f;
		s.headEquipment = s.chestEquipment = s.legsEquipment = s.feetEquipment = ItemStack.EMPTY;

		s.skin = DefaultPlayerSkin.getDefaultSkin();
		s.capeFlap = s.capeLean = s.capeLean2 = 0.0f;
		s.arrowCount = s.stingerCount = 0;
		s.isSpectator = false;
		s.showHat = s.showJacket = s.showCape = true;
		s.showLeftPants = s.showRightPants = s.showLeftSleeve = s.showRightSleeve = true;
		s.fallFlyingTimeInTicks = 0.0f;
		s.shouldApplyFlyingYRot = false;
		s.flyingYRot = 0.0f;
		s.parrotOnLeftShoulder = s.parrotOnRightShoulder = null;
		s.id = 0;
		s.showExtraEars = false;
		clearItem(s.heldOnHead);
	}

	private static void clearItem(ItemStackRenderState item) {
		if (item != null && item != SharedEmptyItemRenderState.INSTANCE) {
			item.clear();
		}
	}

	/** Called for each new or reused state, with the slot of its renderer. */
	public static EntityRenderState begin(EntityRenderState state, int slot) {
		ownExtraction = slot >= 0;
		if (slot >= 0 && state instanceof EntityStatePoolOwnership own) {
			own.ephemera$allowPooling();
		}
		return state;
	}

	/**
	 * Vanilla copies every worn and held stack into the state. A state extracted here is drawn and
	 * dropped before anything can change the stack, so it can point at the entity's own.
	 */
	public static ItemStack stackForState(ItemStack stack) {
		return ownExtraction && isEntityExtractActive() ? stack : stack.copy();
	}

	private static void resetEntityBase(EntityRenderState s) {
		s.entityType = null;
		s.x = 0.0;
		s.y = 0.0;
		s.z = 0.0;
		s.ageInTicks = 0.0f;
		s.boundingBoxWidth = 0.0f;
		s.boundingBoxHeight = 0.0f;
		s.eyeHeight = 0.0f;
		s.distanceToCameraSq = 0.0;
		s.isInvisible = false;
		s.isDiscrete = false;
		s.displayFireAnimation = false;
		s.lightCoords = FULL_BRIGHT_LIGHT;
		s.outlineColor = 0;
		s.passengerOffset = null;
		s.nameTag = null;
		s.scoreText = null;
		s.nameTagAttachment = null;
		s.leashStates = null;
		s.shadowRadius = 0.0f;
		if (s.shadowPieces instanceof ArrayList<?> list) {
			list.clear();
		}
		clearFabricExtraData(s);
	}

	private static void resetDisplayBase(DisplayEntityRenderState s) {
		s.renderState = null;
		s.interpolationProgress = 0.0f;
		s.entityYRot = s.entityXRot = s.cameraYRot = s.cameraXRot = 0.0f;
	}

	private static void resetTextDisplay(TextDisplayEntityRenderState s) {
		resetDisplayBase(s);
		s.textRenderState = null;
		s.cachedInfo = null;
	}

	private static void resetLivingBase(LivingEntityRenderState s) {
		s.bodyRot = 0.0f;
		s.yRot = 0.0f;
		s.xRot = 0.0f;
		s.deathTime = 0.0f;
		s.walkAnimationPos = 0.0f;
		s.walkAnimationSpeed = 0.0f;
		s.scale = 1.0f;
		s.ageScale = 1.0f;
		s.ticksSinceKineticHitFeedback = 0.0f;
		s.isUpsideDown = false;
		s.isFullyFrozen = false;
		s.isBaby = false;
		s.isInWater = false;
		s.isAutoSpinAttack = false;
		s.hasRedOverlay = false;
		s.isInvisibleToPlayer = false;
		s.bedOrientation = null;
		s.pose = Pose.STANDING;
		clearItem(s.headItem);
		s.wornHeadAnimationPos = 0.0f;
		s.wornHeadType = null;
		s.wornHeadProfile = null;
	}

	static void resetBlockEntityState(int slot, BlockEntityRenderState state) {
		state.blockPos = BlockPos.ZERO;
		((BlockEntityStateResetAccess) state).ephemera$setBlockState(Blocks.AIR.defaultBlockState());
		state.blockEntityType = BlockEntityTypes.TEST_BLOCK;
		state.lightCoords = 0;
		state.breakProgress = null;
		clearFabricExtraData(state);
		switch (slot) {
			case BE_SLOT_CHEST -> {
				ChestRenderState s = (ChestRenderState) state;
				s.type = ChestType.SINGLE;
				s.open = 0.0f;
				s.facing = Direction.SOUTH;
				s.material = ChestRenderState.ChestMaterialType.REGULAR;
			}
			case BE_SLOT_BED -> {
				BedRenderState s = (BedRenderState) state;
				s.color = DyeColor.WHITE;
				s.facing = Direction.NORTH;
				s.part = null;
			}
			default -> throw new IllegalArgumentException("Unknown block entity pool slot: " + slot);
		}
	}

	private static final Class<?> FABRIC_RENDER_STATE_CLASS;
	private static final MethodHandle CLEAR_FABRIC_EXTRA_DATA;

	static {
		Class<?> cls = null;
		MethodHandle mh = null;
		try {
			cls = Class.forName(
				"net.fabricmc.fabric.api.client.rendering.v1.FabricRenderState",
				false,
				RenderStatePool.class.getClassLoader());
			mh = MethodHandles.publicLookup()
				.findVirtual(cls, "clearExtraData", MethodType.methodType(void.class))
				.asType(MethodType.methodType(void.class, Object.class));
		} catch (Throwable ignored) {
			cls = null;
			mh = null;
		}
		FABRIC_RENDER_STATE_CLASS = cls;
		CLEAR_FABRIC_EXTRA_DATA = mh;
	}

	private static void clearFabricExtraData(Object state) {
		Class<?> iface = FABRIC_RENDER_STATE_CLASS;
		MethodHandle clear = CLEAR_FABRIC_EXTRA_DATA;
		if (clear == null || iface == null || !iface.isInstance(state)) {
			return;
		}
		try {
			clear.invokeExact(state);
		} catch (UnsupportedOperationException ignored) {
			// Default interface stub throws only in unmixed unit tests.
		} catch (Throwable t) {
			if (t instanceof Error e) {
				throw e;
			}
		}
	}

	static int entityPooledCount(int slot) {
		return ENTITY_POOL_COUNTS[slot];
	}

	static int blockEntityPooledCount(int slot) {
		return BE_POOL_COUNTS[slot];
	}

	static void bindRenderThreadForTest(Thread t) {
		renderThread = t;
	}

	static void resetForTest() {
		clear();
		Arrays.fill(ENTITY_SLOT_VERIFIED, (byte) 0);
		Arrays.fill(BE_SLOT_VERIFIED, (byte) 0);
	}
}
