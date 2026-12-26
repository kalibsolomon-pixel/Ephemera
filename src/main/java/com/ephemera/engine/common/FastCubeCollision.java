package com.ephemera.engine.common;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import com.ephemera.core.terrain.SectionHints;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.jspecify.annotations.Nullable;

/**
 * Zero-allocation full-cube + empty-block AABB collision solver matching vanilla
 * {@link Entity#collideBoundingBox} and {@code Shapes.collide} bit-for-bit.
 *
 * <p>Covers both entity movement and particle physics across air, fluids, and full solid cubes
 * (stone, dirt, grass, glass, leaves, glowstone, obsidian, redstone, etc.) without allocating
 * {@code CollisionContext}, {@code AABB.expandTowards}, {@code BlockCollisions},
 * {@code VoxelShape}, or {@code ImmutableList}. Bails out immediately (returning {@code false})
 * whenever any non-full solid shape, oversized block (fence/wall) below, unloaded chunk, world
 * border proximity, or large swept volume is encountered so vanilla handles every edge case.
 */
public final class FastCubeCollision {
	private static final double EPS = 1.0E-7;

	private static final ThreadLocal<BlockPos.MutableBlockPos> SCRATCH_POS =
		ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
	private static final ThreadLocal<double[]> SCRATCH_OUT =
		ThreadLocal.withInitial(() -> new double[3]);

	/**
	 * Third-party modded blocks may override {@code BlockBehaviour#getCollisionShape} in a way that
	 * depends on {@link CollisionContext} (e.g. entity-filtered barriers or modded scaffolding).
	 * Vanilla blocks' context-sensitive cases ({@code SCAFFOLDING}, {@code POWDER_SNOW},
	 * {@code LiquidBlock}) are checked explicitly above; any non-vanilla block class overriding
	 * {@code getCollisionShape} bails out to vanilla so {@code CollisionContext.of(entity)} runs.
	 */
	private static final ClassValue<Boolean> MODDED_CUSTOM_COLLISION = new ClassValue<>() {
		@Override
		protected Boolean computeValue(Class<?> type) {
			if (type.getName().startsWith("net.minecraft.")) {
				return Boolean.FALSE;
			}
			for (Class<?> c = type; c != null && c != BlockBehaviour.class && c != Object.class; c = c.getSuperclass()) {
				if (c.getName().startsWith("net.minecraft.")) {
					return Boolean.FALSE;
				}
				try {
					c.getDeclaredMethod(GameNames.member("getCollisionShape"),
						BlockState.class, BlockGetter.class, BlockPos.class, CollisionContext.class);
					return Boolean.TRUE;
				} catch (NoSuchMethodException ignored) {
				} catch (Throwable t) {
					return Boolean.TRUE;
				}
			}
			return Boolean.FALSE;
		}
	};

	private static final int CELL_EMPTY = 0;
	private static final int CELL_FULL = 1;
	private static final int CELL_FALLBACK = 2;

	private static boolean intersectsUnitCube(
		double minX, double maxX, double minY, double maxY, double minZ, double maxZ,
		int wx, int wy, int wz
	) {
		return (maxX > wx) & (minX < wx + 1) & (maxY > wy) & (minY < wy + 1) & (maxZ > wz) & (minZ < wz + 1);
	}

	private static int classifyNonHintedCell(
		Level level,
		LevelChunkSection sec,
		int lx, int ly, int lz,
		int wx, int wy, int wz,
		int edgeCount,
		boolean lavaIsEmpty,
		@Nullable LivingEntity fluidStander,
		BlockPos.MutableBlockPos mpos
	) {
		BlockState state = sec.getBlockState(lx, ly, lz);
		if (state.isAir()) {
			return CELL_EMPTY;
		}
		if (edgeCount != 0) {
			// Neighboring fences/walls/moving pistons/oversized blocks can protrude into the swept box.
			return state.hasLargeCollisionShape() ? CELL_FALLBACK : CELL_EMPTY;
		}
		Block block = state.getBlock();
		if (lavaIsEmpty && (block == Blocks.WATER || block == Blocks.LAVA)) {
			return CELL_EMPTY;
		}
		if (fluidStander != null && block instanceof LiquidBlock) {
			// Vanilla LiquidBlock#getCollisionShape under CollisionContext.of(entity):
			// standable source fluids are full solids (e.g. Strider on lava), all
			// other fluid cells stay empty. The empty-context 2-arg query below can
			// never produce the standable shape, so let vanilla resolve it.
			return fluidStander.canStandOnFluid(state.getFluidState()) ? CELL_FALLBACK : CELL_EMPTY;
		}
		if (block == Blocks.WATER || block == Blocks.LAVA) {
			// Entity whose context yields an empty shape for vanilla fluids
			// (non-LivingEntity, or LivingEntity keeping the base canStandOnFluid).
			return CELL_EMPTY;
		}
		if (block == Blocks.SCAFFOLDING || block == Blocks.POWDER_SNOW
			|| block == Blocks.MOVING_PISTON || state.hasLargeCollisionShape()
			|| MODDED_CUSTOM_COLLISION.get(block.getClass())) {
			return CELL_FALLBACK;
		}
		mpos.set(wx, wy, wz);
		if (state.isCollisionShapeFullBlock(level, mpos)) {
			return CELL_FULL;
		}
		return state.getCollisionShape(level, mpos).isEmpty() ? CELL_EMPTY : CELL_FALLBACK;
	}

	private static void resolveSolidAxes(
		long solidMask,
		int x0, int y0, int z0, int nx, int nz,
		double boxMinX, double boxMinY, double boxMinZ,
		double boxMaxX, double boxMaxY, double boxMaxZ,
		double dx, double dy, double dz,
		double[] out
	) {
		double curMinX = boxMinX;
		double curMaxX = boxMaxX;
		double curMinY = boxMinY;
		double curMaxY = boxMaxY;
		double curMinZ = boxMinZ;
		double curMaxZ = boxMaxZ;

		// Vanilla Direction.axisStepOrder(Vec3): Y first, then Z before X iff |dx| < |dz|.
		double resY = dy;
		if (resY != 0.0) {
			resY = collideAxisY(solidMask, x0, y0, z0, nx, nz, curMinX, curMaxX, curMinY, curMaxY, curMinZ, curMaxZ, resY);
			curMinY += resY;
			curMaxY += resY;
		}

		double resX = dx;
		double resZ = dz;
		if (Math.abs(dx) < Math.abs(dz)) {
			if (resZ != 0.0) {
				resZ = collideAxisZ(solidMask, x0, y0, z0, nx, nz, curMinX, curMaxX, curMinY, curMaxY, curMinZ, curMaxZ, resZ);
				curMinZ += resZ;
				curMaxZ += resZ;
			}
			if (resX != 0.0) {
				resX = collideAxisX(solidMask, x0, y0, z0, nx, nz, curMinX, curMaxX, curMinY, curMaxY, curMinZ, curMaxZ, resX);
			}
		} else {
			if (resX != 0.0) {
				resX = collideAxisX(solidMask, x0, y0, z0, nx, nz, curMinX, curMaxX, curMinY, curMaxY, curMinZ, curMaxZ, resX);
				curMinX += resX;
				curMaxX += resX;
			}
			if (resZ != 0.0) {
				resZ = collideAxisZ(solidMask, x0, y0, z0, nx, nz, curMinX, curMaxX, curMinY, curMaxY, curMinZ, curMaxZ, resZ);
			}
		}

		out[0] = resX;
		out[1] = resY;
		out[2] = resZ;
	}

	private FastCubeCollision() {}

	/**
	 * Zero-allocation primitive equivalent of
	 * {@code new AABB(bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ).collidedAlongVector(new Vec3(dx, dy, dz), boxes)},
	 * bit-exact with vanilla's Minkowski inflation, {@link AABB#contains(double, double, double)},
	 * and {@link AABB#clip(double, double, double, double, double, double, net.minecraft.world.phys.Vec3, net.minecraft.world.phys.Vec3)}.
	 */
	public static boolean collidedAlongVector(
		double bMinX, double bMinY, double bMinZ,
		double bMaxX, double bMaxY, double bMaxZ,
		double dx, double dy, double dz,
		java.util.List<AABB> boxes
	) {
		int n = boxes.size();
		if (n == 0) {
			return false;
		}
		double sx = Mth.lerp(0.5, bMinX, bMaxX);
		double sy = Mth.lerp(0.5, bMinY, bMaxY);
		double sz = Mth.lerp(0.5, bMinZ, bMaxZ);
		double ex = sx + dx;
		double ey = sy + dy;
		double ez = sz + dz;
		// Match AABB.clip's exact IEEE-754 delta (end - start) after adding delta to start.
		double cdx = ex - sx;
		double cdy = ey - sy;
		double cdz = ez - sz;
		double infX = (bMaxX - bMinX) * 0.5 - EPS;
		double infY = (bMaxY - bMinY) * 0.5 - EPS;
		double infZ = (bMaxZ - bMinZ) * 0.5 - EPS;

		for (int i = 0; i < n; i++) {
			AABB box = boxes.get(i);
			double minX = box.minX - infX;
			double maxX = box.maxX + infX;
			double minY = box.minY - infY;
			double maxY = box.maxY + infY;
			double minZ = box.minZ - infZ;
			double maxZ = box.maxZ + infZ;
			if ((ex >= minX && ex < maxX && ey >= minY && ey < maxY && ez >= minZ && ez < maxZ)
				|| (sx >= minX && sx < maxX && sy >= minY && sy < maxY && sz >= minZ && sz < maxZ)) {
				return true;
			}
			// AABB.getDirection returns non-null iff at least one face hits with 0 < t < 1.
			if (cdx > EPS) {
				if (clipFaceHit(cdx, cdy, cdz, minX, minY, maxY, minZ, maxZ, sx, sy, sz)) return true;
			} else if (cdx < -EPS) {
				if (clipFaceHit(cdx, cdy, cdz, maxX, minY, maxY, minZ, maxZ, sx, sy, sz)) return true;
			}
			if (cdy > EPS) {
				if (clipFaceHit(cdy, cdz, cdx, minY, minZ, maxZ, minX, maxX, sy, sz, sx)) return true;
			} else if (cdy < -EPS) {
				if (clipFaceHit(cdy, cdz, cdx, maxY, minZ, maxZ, minX, maxX, sy, sz, sx)) return true;
			}
			if (cdz > EPS) {
				if (clipFaceHit(cdz, cdx, cdy, minZ, minX, maxX, minY, maxY, sz, sx, sy)) return true;
			} else if (cdz < -EPS) {
				if (clipFaceHit(cdz, cdx, cdy, maxZ, minX, maxX, minY, maxY, sz, sx, sy)) return true;
			}
		}
		return false;
	}

	private static boolean clipFaceHit(
		double dPrimary, double dA, double dB,
		double plane, double minA, double maxA, double minB, double maxB,
		double sPrimary, double sA, double sB
	) {
		double t = (plane - sPrimary) / dPrimary;
		double hitA = sA + t * dA;
		double hitB = sB + t * dB;
		return 0.0 < t && t < 1.0
			&& minA - EPS < hitA && hitA < maxA + EPS
			&& minB - EPS < hitB && hitB < maxB + EPS;
	}

	public static double[] scratchOut() {
		return SCRATCH_OUT.get();
	}

	/**
	 * Fast check for {@code CollisionGetter.noBlockCollision(entity, box, false)}.
	 *
	 * @return {@code 1} if definitely no block collision, {@code 0} if definitely colliding with a
	 *         full solid block, or {@code -1} to fall back to vanilla {@code BlockCollisions}
	 */
	public static int tryNoBlockCollision(Level level, @Nullable Entity entity, AABB box) {
		if (LevelAccess.isDebug(level)) {
			return -1;
		}
		int x0 = Mth.floor(box.minX - EPS);
		int x1 = Mth.floor(box.maxX + EPS);
		int y0 = Mth.floor(box.minY - EPS);
		int y1 = Mth.floor(box.maxY + EPS);
		int z0 = Mth.floor(box.minZ - EPS);
		int z1 = Mth.floor(box.maxZ + EPS);

		int nx = x1 - x0 + 1;
		int ny = y1 - y0 + 1;
		int nz = z1 - z0 + 1;
		if (nx <= 0 || ny <= 0 || nz <= 0 || (long) nx * ny * nz > 64L) {
			return -1;
		}
		int minLevelY = level.getMinY();
		int maxLevelY = level.getMaxY();
		if (y0 < minLevelY || y1 > maxLevelY) {
			return -1;
		}
		int minSecY = minLevelY >> 4;
		int scanX0 = x0 - 1;
		int scanX1 = x1 + 1;
		int scanY0 = y0 > minLevelY ? y0 - 1 : y0;
		int scanY1 = y1 < maxLevelY ? y1 + 1 : y1;
		int scanZ0 = z0 - 1;
		int scanZ1 = z1 + 1;
		int cx0 = scanX0 >> 4;
		int cx1 = scanX1 >> 4;
		int cz0 = scanZ0 >> 4;
		int cz1 = scanZ1 >> 4;
		int sy0 = (scanY0 >> 4) - minSecY;
		int sy1 = (scanY1 >> 4) - minSecY;

		FastChunkLookup fastLookup = level instanceof FastChunkLookup f ? f : null;
		boolean lavaIsEmpty = entity == null || entity instanceof ItemEntity;
		LivingEntity fluidStander = entity instanceof LivingEntity living
			&& EntityClassIndex.canStandOnFluidOverride(living.getClass()) ? living : null;
		BlockPos.MutableBlockPos mpos = SCRATCH_POS.get();

		for (int cz = cz0; cz <= cz1; cz++) {
			int lz0 = (cz == cz0) ? (scanZ0 & 15) : 0;
			int lz1 = (cz == cz1) ? (scanZ1 & 15) : 15;
			int bzBase = cz << 4;
			for (int cx = cx0; cx <= cx1; cx++) {
				LevelChunk lc;
				if (fastLookup != null) {
					lc = fastLookup.ephemera$getLoadedChunk(cx, cz);
				} else {
					ChunkAccess chunk = level.getChunk(cx, cz, ChunkStatus.FULL, false);
					lc = chunk instanceof LevelChunk full ? full : null;
				}
				if (lc == null) {
					return -1;
				}
				LevelChunkSection[] sections = lc.getSections();
				int lx0 = (cx == cx0) ? (scanX0 & 15) : 0;
				int lx1 = (cx == cx1) ? (scanX1 & 15) : 15;
				int bxBase = cx << 4;

				for (int sy = sy0; sy <= sy1; sy++) {
					if (sy < 0 || sy >= sections.length) {
						return -1;
					}
					LevelChunkSection sec = sections[sy];
					if (sec == null || sec.hasOnlyAir()) {
						continue;
					}
					SectionHints hints = SectionHintAccess.get(sec);
					int secWorldY = (sy + minSecY) << 4;
					int ly0 = (sy == sy0) ? (scanY0 & 15) : 0;
					int ly1 = (sy == sy1) ? (scanY1 & 15) : 15;
					for (int ly = ly0; ly <= ly1; ly++) {
						int wy = secWorldY + ly;
						int yOut = (wy < y0 || wy > y1) ? 1 : 0;
						for (int lz = lz0; lz <= lz1; lz++) {
							int wz = bzBase + lz;
							int yzOut = yOut + ((wz < z0 || wz > z1) ? 1 : 0);
							for (int lx = lx0; lx <= lx1; lx++) {
								int wx = bxBase + lx;
								int edgeCount = yzOut + ((wx < x0 || wx > x1) ? 1 : 0);
								if (edgeCount == 3) {
									continue;
								}
								if (hints != null) {
									int kind = hints.collision(lx, ly, lz);
									if (kind == SectionHints.EMPTY) continue;
									if (kind == SectionHints.FULL) {
										if (edgeCount != 0) continue;
										if (box.maxX - EPS > wx && box.minX + EPS < wx + 1
										&& box.maxY - EPS > wy && box.minY + EPS < wy + 1
										&& box.maxZ - EPS > wz && box.minZ + EPS < wz + 1) return 0;
										continue;
									}
								}
								BlockState state = sec.getBlockState(lx, ly, lz);
								if (state.isAir()) {
									continue;
								}
								if (edgeCount != 0) {
									if (state.hasLargeCollisionShape()) {
										return -1;
									}
									continue;
								}
								Block block = state.getBlock();
								if (lavaIsEmpty && (block == Blocks.WATER || block == Blocks.LAVA)) {
									continue;
								}
								if (fluidStander != null && block instanceof LiquidBlock) {
									// Vanilla LiquidBlock#getCollisionShape under CollisionContext.of(entity):
									// standable source fluids are full solids (e.g. Strider on lava), all
									// other fluid cells stay empty. The empty-context 2-arg query below can
									// never produce the standable shape, so let vanilla resolve it.
									if (!fluidStander.canStandOnFluid(state.getFluidState())) {
										continue;
									}
									return -1;
								}
								if (block == Blocks.WATER || block == Blocks.LAVA) {
									// Entity whose context yields an empty shape for vanilla fluids
									// (non-LivingEntity, or LivingEntity keeping the base canStandOnFluid).
									continue;
								}
								if (block == Blocks.SCAFFOLDING || block == Blocks.POWDER_SNOW
									|| block == Blocks.MOVING_PISTON || state.hasLargeCollisionShape()
									|| MODDED_CUSTOM_COLLISION.get(block.getClass())) {
									return -1;
								}
								mpos.set(wx, wy, wz);
								if (state.isCollisionShapeFullBlock(level, mpos)) {
									if (box.maxX - EPS > wx && box.minX + EPS < wx + 1
										&& box.maxY - EPS > wy && box.minY + EPS < wy + 1
										&& box.maxZ - EPS > wz && box.minZ + EPS < wz + 1) {
										return 0;
									}
								} else if (!state.getCollisionShape(level, mpos).isEmpty()) {
									return -1;
								}
							}
						}
					}
				}
			}
		}
		return 1;
	}

	/**
	 * Attempts to resolve block collisions for moving {@code box} by {@code (dx, dy, dz)}.
	 *
	 * @param level world to query
	 * @param entity colliding entity, or {@code null} for particles / context-only queries
	 * @param box starting bounding box
	 * @param dx desired X delta
	 * @param dy desired Y delta
	 * @param dz desired Z delta
	 * @param out length-3 array receiving {@code (resX, resY, resZ)} when returning {@code true}
	 * @return {@code true} if resolved exactly; {@code false} to fall back to vanilla
	 */
	public static boolean tryCollide(
		Level level,
		@Nullable Entity entity,
		AABB box,
		double dx,
		double dy,
		double dz,
		double[] out
	) {
		return tryCollide(level, entity, box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ, dx, dy, dz, out);
	}

	/**
	 * Primitive-coordinate overload avoiding {@code AABB} materialization for particles and
	 * scratch-box collision checks.
	 */
	public static boolean tryCollide(
		Level level,
		@Nullable Entity entity,
		double boxMinX,
		double boxMinY,
		double boxMinZ,
		double boxMaxX,
		double boxMaxY,
		double boxMaxZ,
		double dx,
		double dy,
		double dz,
		double[] out
	) {
		if (LevelAccess.isDebug(level)) {
			return false;
		}
		double minX = dx < 0.0 ? boxMinX + dx : boxMinX;
		double maxX = dx > 0.0 ? boxMaxX + dx : boxMaxX;
		double minY = dy < 0.0 ? boxMinY + dy : boxMinY;
		double maxY = dy > 0.0 ? boxMaxY + dy : boxMaxY;
		double minZ = dz < 0.0 ? boxMinZ + dz : boxMinZ;
		double maxZ = dz > 0.0 ? boxMaxZ + dz : boxMaxZ;

		if (entity != null) {
			WorldBorder border = level.getWorldBorder();
			if (minX <= border.getMinX() + 1.0 || maxX >= border.getMaxX() - 1.0
				|| minZ <= border.getMinZ() + 1.0 || maxZ >= border.getMaxZ() - 1.0) {
				return false;
			}
		}

		int x0 = Mth.floor(minX - EPS);
		int x1 = Mth.floor(maxX + EPS);
		int y0 = Mth.floor(minY - EPS);
		int y1 = Mth.floor(maxY + EPS);
		int z0 = Mth.floor(minZ - EPS);
		int z1 = Mth.floor(maxZ + EPS);

		int nx = x1 - x0 + 1;
		int ny = y1 - y0 + 1;
		int nz = z1 - z0 + 1;
		if (nx <= 0 || ny <= 0 || nz <= 0 || (long) nx * ny * nz > 64L) {
			return false;
		}

		int minLevelY = level.getMinY();
		int maxLevelY = level.getMaxY();
		if (y0 < minLevelY || y1 > maxLevelY) {
			return false;
		}
		int minSecY = minLevelY >> 4;
		int scanX0 = x0 - 1;
		int scanX1 = x1 + 1;
		int scanY0 = y0 > minLevelY ? y0 - 1 : y0;
		int scanY1 = y1 < maxLevelY ? y1 + 1 : y1;
		int scanZ0 = z0 - 1;
		int scanZ1 = z1 + 1;
		int cx0 = scanX0 >> 4;
		int cx1 = scanX1 >> 4;
		int cz0 = scanZ0 >> 4;
		int cz1 = scanZ1 >> 4;
		int sy0 = (scanY0 >> 4) - minSecY;
		int sy1 = (scanY1 >> 4) - minSecY;

		FastChunkLookup fastLookup = level instanceof FastChunkLookup f ? f : null;
		boolean lavaIsEmpty = entity == null || entity instanceof ItemEntity;
		LivingEntity fluidStander = entity instanceof LivingEntity living
			&& EntityClassIndex.canStandOnFluidOverride(living.getClass()) ? living : null;
		BlockPos.MutableBlockPos mpos = SCRATCH_POS.get();
		long solidMask = 0L;

		for (int cz = cz0; cz <= cz1; cz++) {
			int lz0 = (cz == cz0) ? (scanZ0 & 15) : 0;
			int lz1 = (cz == cz1) ? (scanZ1 & 15) : 15;
			int bzBase = cz << 4;
			for (int cx = cx0; cx <= cx1; cx++) {
				LevelChunk lc;
				if (fastLookup != null) {
					lc = fastLookup.ephemera$getLoadedChunk(cx, cz);
				} else {
					ChunkAccess chunk = level.getChunk(cx, cz, ChunkStatus.FULL, false);
					lc = chunk instanceof LevelChunk full ? full : null;
				}
				if (lc == null) {
					return false;
				}
				LevelChunkSection[] sections = lc.getSections();
				int lx0 = (cx == cx0) ? (scanX0 & 15) : 0;
				int lx1 = (cx == cx1) ? (scanX1 & 15) : 15;
				int bxBase = cx << 4;

				for (int sy = sy0; sy <= sy1; sy++) {
					if (sy < 0 || sy >= sections.length) {
						return false;
					}
					LevelChunkSection sec = sections[sy];
					if (sec == null || sec.hasOnlyAir()) {
						continue;
					}
					SectionHints hints = SectionHintAccess.get(sec);
					int secWorldY = (sy + minSecY) << 4;
					int ly0 = (sy == sy0) ? (scanY0 & 15) : 0;
					int ly1 = (sy == sy1) ? (scanY1 & 15) : 15;
					for (int ly = ly0; ly <= ly1; ly++) {
						int wy = secWorldY + ly;
						int yOut = (wy < y0 || wy > y1) ? 1 : 0;
						int yOff = (wy - y0) * nz;
						for (int lz = lz0; lz <= lz1; lz++) {
							int wz = bzBase + lz;
							int yzOut = yOut + ((wz < z0 || wz > z1) ? 1 : 0);
							int zOff = (yOff + (wz - z0)) * nx;
							for (int lx = lx0; lx <= lx1; lx++) {
								int wx = bxBase + lx;
								int edgeCount = yzOut + ((wx < x0 || wx > x1) ? 1 : 0);
								if (edgeCount == 3) {
									continue;
								}
								if (hints != null) {
									int kind = hints.collision(lx, ly, lz);
									if (kind == SectionHints.EMPTY) continue;
									if (kind == SectionHints.FULL) {
										if (edgeCount == 0 && intersectsUnitCube(minX, maxX, minY, maxY, minZ, maxZ, wx, wy, wz)) {
											solidMask |= 1L << (zOff + (wx - x0));
										}
										continue;
									}
								}
								int cell = classifyNonHintedCell(
									level, sec, lx, ly, lz, wx, wy, wz, edgeCount, lavaIsEmpty, fluidStander, mpos);
								if (cell == CELL_EMPTY) {
									continue;
								}
								if (cell == CELL_FALLBACK) {
									return false;
								}
								// Match vanilla BlockCollisions: only include full cubes whose interior
								// actually intersects the swept box so touching boundary cubes don't
								// falsely zero sub-EPS movement.
								if (intersectsUnitCube(minX, maxX, minY, maxY, minZ, maxZ, wx, wy, wz)) {
									solidMask |= 1L << (zOff + (wx - x0));
								}
							}
						}
					}
				}
			}
		}

		if (solidMask == 0L) {
			out[0] = dx;
			out[1] = dy;
			out[2] = dz;
			return true;
		}

		resolveSolidAxes(
			solidMask, x0, y0, z0, nx, nz,
			boxMinX, boxMinY, boxMinZ, boxMaxX, boxMaxY, boxMaxZ,
			dx, dy, dz, out);
		return true;
	}

	private static double collideAxisY(
		long mask, int x0, int y0, int z0, int nx, int nz,
		double minX, double maxX, double minY, double maxY, double minZ, double maxZ,
		double dy
	) {
		if (Math.abs(dy) < EPS) {
			return 0.0;
		}
		int strideY = nx * nz;
		long m = mask;
		while (m != 0L) {
			int bit = Long.numberOfTrailingZeros(m);
			m &= m - 1L;
			int iy = bit / strideY;
			int rem = bit - iy * strideY;
			int iz = rem / nx;
			int ix = rem - iz * nx;
			int bx = x0 + ix;
			int bz = z0 + iz;
			if (maxX - EPS <= bx || minX + EPS >= bx + 1 || maxZ - EPS <= bz || minZ + EPS >= bz + 1) {
				continue;
			}
			int by = y0 + iy;
			if (dy > 0.0) {
				if (maxY - EPS <= by) {
					double d = by - maxY;
					if (d >= -EPS && d < dy) {
						dy = d;
						if (Math.abs(dy) < EPS) {
							return 0.0;
						}
					}
				}
			} else {
				int top = by + 1;
				if (minY + EPS >= top) {
					double d = top - minY;
					if (d <= EPS && d > dy) {
						dy = d;
						if (Math.abs(dy) < EPS) {
							return 0.0;
						}
					}
				}
			}
		}
		return dy;
	}

	private static double collideAxisX(
		long mask, int x0, int y0, int z0, int nx, int nz,
		double minX, double maxX, double minY, double maxY, double minZ, double maxZ,
		double dx
	) {
		if (Math.abs(dx) < EPS) {
			return 0.0;
		}
		int strideY = nx * nz;
		long m = mask;
		while (m != 0L) {
			int bit = Long.numberOfTrailingZeros(m);
			m &= m - 1L;
			int iy = bit / strideY;
			int rem = bit - iy * strideY;
			int iz = rem / nx;
			int ix = rem - iz * nx;
			int by = y0 + iy;
			int bz = z0 + iz;
			if (maxY - EPS <= by || minY + EPS >= by + 1 || maxZ - EPS <= bz || minZ + EPS >= bz + 1) {
				continue;
			}
			int bx = x0 + ix;
			if (dx > 0.0) {
				if (maxX - EPS <= bx) {
					double d = bx - maxX;
					if (d >= -EPS && d < dx) {
						dx = d;
						if (Math.abs(dx) < EPS) {
							return 0.0;
						}
					}
				}
			} else {
				int right = bx + 1;
				if (minX + EPS >= right) {
					double d = right - minX;
					if (d <= EPS && d > dx) {
						dx = d;
						if (Math.abs(dx) < EPS) {
							return 0.0;
						}
					}
				}
			}
		}
		return dx;
	}

	private static double collideAxisZ(
		long mask, int x0, int y0, int z0, int nx, int nz,
		double minX, double maxX, double minY, double maxY, double minZ, double maxZ,
		double dz
	) {
		if (Math.abs(dz) < EPS) {
			return 0.0;
		}
		int strideY = nx * nz;
		long m = mask;
		while (m != 0L) {
			int bit = Long.numberOfTrailingZeros(m);
			m &= m - 1L;
			int iy = bit / strideY;
			int rem = bit - iy * strideY;
			int iz = rem / nx;
			int ix = rem - iz * nx;
			int bx = x0 + ix;
			int by = y0 + iy;
			if (maxX - EPS <= bx || minX + EPS >= bx + 1 || maxY - EPS <= by || minY + EPS >= by + 1) {
				continue;
			}
			int bz = z0 + iz;
			if (dz > 0.0) {
				if (maxZ - EPS <= bz) {
					double d = bz - maxZ;
					if (d >= -EPS && d < dz) {
						dz = d;
						if (Math.abs(dz) < EPS) {
							return 0.0;
						}
					}
				}
			} else {
				int south = bz + 1;
				if (minZ + EPS >= south) {
					double d = south - minZ;
					if (d <= EPS && d > dz) {
						dz = d;
						if (Math.abs(dz) < EPS) {
							return 0.0;
						}
					}
				}
			}
		}
		return dz;
	}
}
