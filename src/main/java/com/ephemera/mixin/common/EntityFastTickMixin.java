package com.ephemera.mixin.common;

import com.ephemera.engine.common.LevelAccess;
import com.ephemera.EphemeraCommon;
import com.ephemera.engine.common.EntityClassIndex;
import com.ephemera.engine.common.FastChunkLookup;
import com.ephemera.engine.common.FastCubeCollision;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.debug.DebugSubscriptions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Zero-allocation fast paths for the hottest per-entity tick operations:
 * <ul>
 *   <li>Both {@link Entity#collideBoundingBox} overloads: resolves air, fluid, and full-cube
 *       block collisions via {@link FastCubeCollision} without allocating {@code BlockCollisions},
 *       {@code CollisionContext}, {@code VoxelShape}, or {@code ImmutableList};</li>
 *   <li>{@link Entity#collide}: skips {@code Level.getEntityCollisions} (and its
 *       {@code EntitySectionStorage} traversal + {@code ArrayList} allocation) when the level
 *       contains no collidable entities (boats/shulkers/minecarts);</li>
 *   <li>{@link Entity#checkInsideBlocks}: short-circuits stationary and sub-block moves whose
 *       swept cells contain only air or blocks that inherit the empty
 *       {@link BlockBehaviour#entityInside} method with empty fluid state.</li>
 * </ul>
 */
@Mixin(Entity.class)
abstract class EntityFastTickMixin {
	@Shadow private Level level;
	@Shadow public boolean noPhysics;
	@Shadow private EntityDimensions dimensions;
	@Shadow public abstract AABB getBoundingBox();
	@Shadow public abstract Vec3 position();
	@Shadow public abstract double getX();
	@Shadow public abstract double getEyeY();
	@Shadow public abstract double getZ();
	@Shadow protected abstract AABB makeBoundingBox(Vec3 pos);

	@Unique
	private static final double EPHEMERA$SINGLE_STEP_DIST_SQR = 0.9999900000002526 * 0.9999900000002526;
	@Unique
	private static final ThreadLocal<BlockPos.MutableBlockPos> EPHEMERA$WALL_POS =
		ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

	/**
	 * @author Ephemera
	 * @reason Eliminates per-tick {@code Vec3}, {@code AABB.ofSize}, {@code BlockPos.betweenClosedStream},
	 *         and capturing lambda allocations in {@link Entity#isInWall()} (~4.9 MB / 6 s on the
	 *         server thread) while keeping bit-exact cell bounds and suffocation checks.
	 */
	@Overwrite
	public boolean isInWall() {
		if (this.noPhysics) {
			return false;
		}
		float w = this.dimensions.width() * 0.8F;
		double halfW = (double) w * 0.5;
		double eyeX = this.getX();
		double eyeY = this.getEyeY();
		double eyeZ = this.getZ();
		double minX = eyeX - halfW;
		double maxX = eyeX + halfW;
		double minY = eyeY - 5.0E-7;
		double maxY = eyeY + 5.0E-7;
		double minZ = eyeZ - halfW;
		double maxZ = eyeZ + halfW;
		int x0 = Mth.floor(minX);
		int x1 = Mth.floor(maxX);
		int y0 = Mth.floor(minY);
		int y1 = Mth.floor(maxY);
		int z0 = Mth.floor(minZ);
		int z1 = Mth.floor(maxZ);
		Level lvl = this.level;
		BlockPos.MutableBlockPos pos = EPHEMERA$WALL_POS.get();
		VoxelShape eyeShape = null;
		for (int y = y0; y <= y1; y++) {
			for (int z = z0; z <= z1; z++) {
				for (int x = x0; x <= x1; x++) {
					pos.set(x, y, z);
					BlockState state = lvl.getBlockState(pos);
					if (!state.isAir() && state.isSuffocating(lvl, pos)) {
						VoxelShape col = state.getCollisionShape(lvl, pos);
						if (col == Shapes.block()) {
							if (maxX - Shapes.EPSILON > (double) x && (double) (x + 1) - Shapes.EPSILON > minX
									&& maxY - Shapes.EPSILON > (double) y && (double) (y + 1) - Shapes.EPSILON > minY
									&& maxZ - Shapes.EPSILON > (double) z && (double) (z + 1) - Shapes.EPSILON > minZ) {
								return true;
							}
							continue;
						}
						if (col.isEmpty()) {
							continue;
						}
						if (eyeShape == null) {
							eyeShape = Shapes.create(new AABB(minX, minY, minZ, maxX, maxY, maxZ));
						}
						if (Shapes.joinIsNotEmpty(col.move(pos), eyeShape, BooleanOp.AND)) {
							return true;
						}
					}
				}
			}
		}
		return false;
	}

	@WrapOperation(
		method = "collide",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/Level;getEntityCollisions(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;)Ljava/util/List;"
		)
	)
	private List<VoxelShape> ephemera$skipEmptyEntityCollisions(
		Level lvl,
		@Nullable Entity entity,
		AABB box,
		Operation<List<VoxelShape>> original
	) {
		if (EphemeraCommon.config().engineFastCollisions
			&& lvl instanceof FastChunkLookup lookup
			&& !lookup.ephemera$hasCollidableEntities()
			&& (entity == null || !EntityClassIndex.canCollideOverride(entity.getClass()))) {
			return List.of();
		}
		return original.call(lvl, entity, box);
	}

	@Redirect(
		method = "getOnPos(F)Lnet/minecraft/core/BlockPos;",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/core/BlockPos;atY(I)Lnet/minecraft/core/BlockPos;")
	)
	private BlockPos ephemera$reuseOnPosWhenSameY(BlockPos pos, int y) {
		return pos.getY() == y && pos.getClass() == BlockPos.class ? pos : pos.atY(y);
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates per-call {@code AABB} ({@code makeBoundingBox} + {@code inflate}),
	 *         {@code Vec3} ({@code subtract}, {@code getCenter}, {@code add}), {@code List.iterator},
	 *         {@code double[1]}, and {@code Optional} allocations (~7.2 MB/6 s across client + server)
	 *         while preserving bit-exact slab intersection parity with {@link AABB#collidedAlongVector}.
	 */
	@Overwrite
	public boolean collidedWithShapeMovingFrom(Vec3 from, Vec3 to, List<AABB> boxes) {
		if (boxes.isEmpty()) {
			return false;
		}
		double minX, minY, minZ, maxX, maxY, maxZ;
		if (!EntityClassIndex.hasMakeBoundingBoxOverride(this.getClass())) {
			float halfW = this.dimensions.width() / 2.0F;
			float h = this.dimensions.height();
			minX = from.x - (double) halfW;
			maxX = from.x + (double) halfW;
			minY = from.y;
			maxY = from.y + (double) h;
			minZ = from.z - (double) halfW;
			maxZ = from.z + (double) halfW;
		} else {
			AABB box = this.makeBoundingBox(from);
			minX = box.minX;
			minY = box.minY;
			minZ = box.minZ;
			maxX = box.maxX;
			maxY = box.maxY;
			maxZ = box.maxZ;
		}
		return FastCubeCollision.collidedAlongVector(
			minX, minY, minZ, maxX, maxY, maxZ,
			to.x - from.x, to.y - from.y, to.z - from.z,
			boxes
		);
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Redirect(
		method = "applyEffectsFromBlocks()V",
		at = @At(value = "INVOKE", target = "Ljava/util/List;addAll(Ljava/util/Collection;)Z")
	)
	private boolean ephemera$drainMovementsWithoutIterator(List target, Collection source) {
		if (source.isEmpty()) {
			return false;
		}
		if (source instanceof ArrayDeque<?> deque) {
			boolean added = false;
			Object item;
			while ((item = deque.pollFirst()) != null) {
				target.add(item);
				added = true;
			}
			return added;
		}
		return target.addAll(source);
	}

	@WrapMethod(
		method = "collideBoundingBox(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/AABB;Lnet/minecraft/world/level/Level;Ljava/util/List;)Lnet/minecraft/world/phys/Vec3;"
	)
	private static Vec3 ephemera$fastCollideBoundingBoxEntity(
		@Nullable Entity entity,
		Vec3 movement,
		AABB box,
		Level level,
		List<VoxelShape> entityCollisions,
		Operation<Vec3> original
	) {
		if (EphemeraCommon.config().engineFastCollisions && entityCollisions.isEmpty()) {
			double[] out = FastCubeCollision.scratchOut();
			if (FastCubeCollision.tryCollide(level, entity, box, movement.x, movement.y, movement.z, out)) {
				double rx = out[0];
				double ry = out[1];
				double rz = out[2];
				if (rx == movement.x && ry == movement.y && rz == movement.z) {
					return movement;
				}
				if (rx == 0.0 && ry == 0.0 && rz == 0.0) {
					return Vec3.ZERO;
				}
				return new Vec3(rx, ry, rz);
			}
		}
		return original.call(entity, movement, box, level, entityCollisions);
	}

	@WrapMethod(
		method = "collideBoundingBox(Lnet/minecraft/world/phys/shapes/CollisionContext;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/AABB;Lnet/minecraft/world/level/Level;Ljava/util/List;)Lnet/minecraft/world/phys/Vec3;"
	)
	private static Vec3 ephemera$fastCollideBoundingBoxContext(
		CollisionContext context,
		Vec3 movement,
		AABB box,
		Level level,
		List<VoxelShape> entityCollisions,
		Operation<Vec3> original
	) {
		if (EphemeraCommon.config().engineFastCollisions
			&& entityCollisions.isEmpty()
			&& context == CollisionContext.empty()) {
			double[] out = FastCubeCollision.scratchOut();
			if (FastCubeCollision.tryCollide(level, null, box, movement.x, movement.y, movement.z, out)) {
				double rx = out[0];
				double ry = out[1];
				double rz = out[2];
				if (rx == movement.x && ry == movement.y && rz == movement.z) {
					return movement;
				}
				if (rx == 0.0 && ry == 0.0 && rz == 0.0) {
					return Vec3.ZERO;
				}
				return new Vec3(rx, ry, rz);
			}
		}
		return original.call(context, movement, box, level, entityCollisions);
	}

	@WrapMethod(
		method = "checkInsideBlocks(Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/entity/InsideBlockEffectApplier$StepBasedCollector;Lit/unimi/dsi/fastutil/longs/LongSet;I)I"
	)
	private int ephemera$fastCheckInsideBlocks(
		Vec3 from,
		Vec3 to,
		InsideBlockEffectApplier.StepBasedCollector collector,
		LongSet visited,
		int remainingSteps,
		Operation<Integer> original
	) {
		if (!EphemeraCommon.config().engineFastCollisions || remainingSteps <= 0) {
			return original.call(from, to, collector, visited, remainingSteps);
		}
		// Vanilla's per-block visitor bails on the first dead entity (lambda$checkInsideBlocks$0);
		// a removed-but-ticking entity must fall back so it never returns a handled count.
		if (!((Entity) (Object) this).isAlive()) {
			return original.call(from, to, collector, visited, remainingSteps);
		}
		Level lvl = this.level;
		if (lvl == null || LevelAccess.isDebug(lvl)) {
			return original.call(from, to, collector, visited, remainingSteps);
		}
		if (lvl instanceof ServerLevel sl
			&& sl.getServer().debugSubscribers().hasAnySubscriberFor(DebugSubscriptions.ENTITY_BLOCK_INTERSECTIONS)) {
			return original.call(from, to, collector, visited, remainingSteps);
		}
		double dx = to.x - from.x;
		double dy = to.y - from.y;
		double dz = to.z - from.z;
		if (dx * dx + dy * dy + dz * dz > EPHEMERA$SINGLE_STEP_DIST_SQR) {
			return original.call(from, to, collector, visited, remainingSteps);
		}
		Vec3 curPos = this.position();
		double toMinX, toMaxX, toMinY, toMaxY, toMinZ, toMaxZ;
		if (to == curPos || (to.x == curPos.x && to.y == curPos.y && to.z == curPos.z)) {
			AABB bbTo = this.getBoundingBox();
			toMinX = bbTo.minX;
			toMaxX = bbTo.maxX;
			toMinY = bbTo.minY;
			toMaxY = bbTo.maxY;
			toMinZ = bbTo.minZ;
			toMaxZ = bbTo.maxZ;
		} else if (!EntityClassIndex.hasMakeBoundingBoxOverride(this.getClass())) {
			float halfW = this.dimensions.width() / 2.0F;
			float h = this.dimensions.height();
			toMinX = to.x - (double) halfW;
			toMaxX = to.x + (double) halfW;
			toMinY = to.y;
			toMaxY = to.y + (double) h;
			toMinZ = to.z - (double) halfW;
			toMaxZ = to.z + (double) halfW;
		} else {
			AABB bbTo = this.makeBoundingBox(to);
			toMinX = bbTo.minX;
			toMaxX = bbTo.maxX;
			toMinY = bbTo.minY;
			toMaxY = bbTo.maxY;
			toMinZ = bbTo.minZ;
			toMaxZ = bbTo.maxZ;
		}
		double eps = 9.999999747378752E-6;
		double minX = (dx < 0.0 ? toMinX : toMinX - dx) + eps;
		double maxX = (dx > 0.0 ? toMaxX : toMaxX - dx) - eps;
		double minY = (dy < 0.0 ? toMinY : toMinY - dy) + eps;
		double maxY = (dy > 0.0 ? toMaxY : toMaxY - dy) - eps;
		double minZ = (dz < 0.0 ? toMinZ : toMinZ - dz) + eps;
		double maxZ = (dz > 0.0 ? toMaxZ : toMaxZ - dz) - eps;

		int x0 = Mth.floor(minX);
		int x1 = Mth.floor(maxX);
		int y0 = Mth.floor(minY);
		int y1 = Mth.floor(maxY);
		int z0 = Mth.floor(minZ);
		int z1 = Mth.floor(maxZ);
		if (x0 > x1 || y0 > y1 || z0 > z1) {
			return 1;
		}
		if ((long) (x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1) > 16L) {
			return original.call(from, to, collector, visited, remainingSteps);
		}
		int minLevelY = lvl.getMinY();
		int maxLevelY = lvl.getMaxY();
		if (y0 < minLevelY || y1 > maxLevelY) {
			return original.call(from, to, collector, visited, remainingSteps);
		}
		int minSecY = minLevelY >> 4;
		int cx0 = x0 >> 4;
		int cx1 = x1 >> 4;
		int cz0 = z0 >> 4;
		int cz1 = z1 >> 4;
		int sy0 = (y0 >> 4) - minSecY;
		int sy1 = (y1 >> 4) - minSecY;
		FastChunkLookup fast = lvl instanceof FastChunkLookup f ? f : null;
		// Vanilla calls state.entityInside(...) and Entity.onInsideBlock(...) for EVERY non-air
		// block in the swept cells (empty base hook in Entity). Entities that override it —
		// ServerPlayer fires CriteriaTriggers.ENTER_BLOCK — must fall back to vanilla on any
		// non-air block so the trigger can advance; pure-air sweeps keep the fast path.
		boolean onInsideBlockOverride = EntityClassIndex.hasOnInsideBlockOverride(this.getClass());

		for (int cz = cz0; cz <= cz1; cz++) {
			int lz0 = (cz == cz0) ? (z0 & 15) : 0;
			int lz1 = (cz == cz1) ? (z1 & 15) : 15;
			for (int cx = cx0; cx <= cx1; cx++) {
				LevelChunk lc;
				if (fast != null) {
					lc = fast.ephemera$getLoadedChunk(cx, cz);
				} else {
					ChunkAccess chunk = lvl.getChunk(cx, cz, ChunkStatus.FULL, false);
					lc = chunk instanceof LevelChunk full ? full : null;
				}
				if (lc == null) {
					return original.call(from, to, collector, visited, remainingSteps);
				}
				LevelChunkSection[] sections = lc.getSections();
				int lx0 = (cx == cx0) ? (x0 & 15) : 0;
				int lx1 = (cx == cx1) ? (x1 & 15) : 15;
				for (int sy = sy0; sy <= sy1; sy++) {
					if (sy < 0 || sy >= sections.length) {
						return original.call(from, to, collector, visited, remainingSteps);
					}
					LevelChunkSection sec = sections[sy];
					if (sec == null || sec.hasOnlyAir()) {
						continue;
					}
					int ly0 = (sy == sy0) ? (y0 & 15) : 0;
					int ly1 = (sy == sy1) ? (y1 & 15) : 15;
					for (int y = ly0; y <= ly1; y++) {
						for (int z = lz0; z <= lz1; z++) {
							for (int x = lx0; x <= lx1; x++) {
								BlockState state = sec.getBlockState(x, y, z);
								if (state.isAir()) {
									continue;
								}
								if (onInsideBlockOverride) {
									return original.call(from, to, collector, visited, remainingSteps);
								}
								if (!state.getFluidState().isEmpty()
									|| EntityClassIndex.hasEntityInside(state.getBlock().getClass())) {
									return original.call(from, to, collector, visited, remainingSteps);
								}
							}
						}
					}
				}
			}
		}
		return 1;
	}
}
