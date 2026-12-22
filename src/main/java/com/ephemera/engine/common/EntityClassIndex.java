package com.ephemera.engine.common;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Class-indexed, thread-safe method-override lookups for the collision fast paths. Vanilla block
 * classes are pre-populated from the registry at mod init so first-tick {@code checkInsideBlocks}
 * lookups never run the reflective hierarchy walk on a ticking thread; entity classes and
 * late/modded registrations populate lazily through the same table (no {@code ClassValue}
 * bootstrap lock, one shared table for the identical collide-override query).
 *
 * <p>Unlike {@code ClassValue}, entries hold strong {@code Class} keys. That is safe here because
 * Fabric/Knot never unloads classes for the lifetime of the process.
 */
public final class EntityClassIndex {
	private static final ConcurrentHashMap<Class<?>, Boolean> HAS_ENTITY_INSIDE = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<Class<?>, Boolean> CAN_COLLIDE_OVERRIDE = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<Class<?>, Boolean> HAS_ON_INSIDE_BLOCK = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<Class<?>, Boolean> HAS_MAKE_BOUNDING_BOX = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<Class<?>, Boolean> CAN_STAND_ON_FLUID_OVERRIDE = new ConcurrentHashMap<>();

	private EntityClassIndex() {}

	/** Called once from mod init after vanilla registries bootstrap; lazy fills handle the rest. */
	public static void prepopulate() {
		try {
			for (Block block : BuiltInRegistries.BLOCK) {
				hasEntityInside(block.getClass());
			}
		} catch (Throwable ignored) {
			// Registries not iterable at this point on some loaders: lazy population still covers
			// every class on first use, just on the ticking thread like before.
		}
	}

	/** True when the hierarchy up to (excluding) {@link BlockBehaviour} declares {@code entityInside}. */
	public static boolean hasEntityInside(Class<?> type) {
		return lookup(HAS_ENTITY_INSIDE, type, BlockBehaviour.class, GameNames.member("entityInside"), null);
	}

	/** True when the hierarchy up to (excluding) {@link Entity} declares a collide override. */
	public static boolean canCollideOverride(Class<?> type) {
		return lookup(CAN_COLLIDE_OVERRIDE, type, Entity.class,
			GameNames.member("canCollideWith"), GameNames.member("canBeCollidedWith"));
	}

	/**
	 * True when the hierarchy up to (excluding) {@link Entity} declares {@code onInsideBlock}.
	 * {@link Entity#onInsideBlock} itself is an empty hook; subclasses like {@code ServerPlayer}
	 * override it to fire {@code CriteriaTriggers.ENTER_BLOCK}, so any non-air block their swept
	 * cells contain must fall back to vanilla instead of taking the air-only fast path.
	 */
	public static boolean hasOnInsideBlockOverride(Class<?> type) {
		return lookup(HAS_ON_INSIDE_BLOCK, type, Entity.class, GameNames.member("onInsideBlock"), null);
	}

	/** True when the hierarchy up to (excluding) {@link Entity} overrides {@code makeBoundingBox(Vec3)}. */
	public static boolean hasMakeBoundingBoxOverride(Class<?> type) {
		return lookup(HAS_MAKE_BOUNDING_BOX, type, Entity.class, GameNames.member("makeBoundingBox"), null);
	}

	/**
	 * True when the hierarchy up to (excluding) {@link LivingEntity} declares
	 * {@code canStandOnFluid}. {@link LivingEntity#canStandOnFluid} is the base hook returning
	 * {@code false}; subclasses like {@code Strider} override it, and for those
	 * {@code LiquidBlock#getCollisionShape(CollisionContext.of(entity))} yields a full block for
	 * standable source fluids — a shape the empty-context 2-arg query can never produce.
	 */
	public static boolean canStandOnFluidOverride(Class<?> type) {
		return lookup(CAN_STAND_ON_FLUID_OVERRIDE, type, LivingEntity.class, GameNames.member("canStandOnFluid"), null);
	}

	private static boolean lookup(ConcurrentHashMap<Class<?>, Boolean> cache, Class<?> type,
								  Class<?> stop, String name, String alternate) {
		Boolean cached = cache.get(type);
		return cached != null ? cached : resolve(cache, type, stop, name, alternate);
	}

	// Cache each ancestor's own result so newly encountered siblings skip shared base methods.
	// Recursive updates to the same map are unsafe inside computeIfAbsent.
	private static boolean resolve(ConcurrentHashMap<Class<?>, Boolean> cache, Class<?> type,
								   Class<?> stop, String name, String alternate) {
		Class<?> parent = type.getSuperclass();
		boolean value = type != stop && (declares(type, name, alternate)
			|| (parent != null && parent != stop && lookup(cache, parent, stop, name, alternate)));
		cache.putIfAbsent(type, value);
		return value;
	}

	private static boolean declares(Class<?> type, String name, String alternate) {
		for (var method : type.getDeclaredMethods()) {
			String candidate = method.getName();
			if (candidate.equals(name) || candidate.equals(alternate)) {
				return true;
			}
		}
		return false;
	}
}
