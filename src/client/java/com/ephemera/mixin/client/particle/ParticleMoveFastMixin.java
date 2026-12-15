package com.ephemera.mixin.client.particle;

import com.ephemera.render.culling.FastParticleMove;
import com.ephemera.render.culling.ParticleMoveAccess;
import java.util.List;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Zero-allocation lazy primitive bounding box and full-cube + air/fluid collision fast path for
 * {@link Particle}.
 *
 * <p>Stores particle bounds in six primitive doubles and materializes {@link #bb} lazily only if a
 * caller invokes {@link #getBoundingBox()}, eliminating per-spawn ({@link #setPos}/{@link #setSize})
 * and per-tick ({@link #move}) {@code AABB} churn (~9.2+ MB / 6 s in {@code dense_world_crowd})
 * while keeping {@code getBoundingBox()} and {@code setBoundingBox(AABB)} bit-exact for vanilla
 * and third-party mods.
 */
@Mixin(Particle.class)
abstract class ParticleMoveFastMixin implements ParticleMoveAccess {
	@Shadow @Final private static double MAXIMUM_COLLISION_VELOCITY_SQUARED;
	@Shadow @Final protected ClientLevel level;
	@Shadow protected double x;
	@Shadow protected double y;
	@Shadow protected double z;
	@Shadow private AABB bb;
	@Shadow protected float bbWidth;
	@Shadow protected float bbHeight;
	@Shadow protected boolean hasPhysics;
	@Shadow private boolean stoppedByCollision;
	@Shadow protected boolean onGround;
	@Shadow protected double xd;
	@Shadow protected double zd;

	@Unique private double ephemera$minX;
	@Unique private double ephemera$minY;
	@Unique private double ephemera$minZ;
	@Unique private double ephemera$maxX;
	@Unique private double ephemera$maxY;
	@Unique private double ephemera$maxZ;
	@Unique private boolean ephemera$bbSync;
	@Unique private boolean ephemera$bbDirty;

	/**
	 * @author Ephemera
	 * @reason Updates primitive bounds directly without allocating an {@code AABB} on every
	 *         particle spawn or teleport.
	 */
	@Overwrite
	public void setPos(double x, double y, double z) {
		this.x = x;
		this.y = y;
		this.z = z;
		float halfW = this.bbWidth / 2.0F;
		float h = this.bbHeight;
		this.ephemera$minX = x - (double) halfW;
		this.ephemera$minY = y;
		this.ephemera$minZ = z - (double) halfW;
		this.ephemera$maxX = x + (double) halfW;
		this.ephemera$maxY = y + (double) h;
		this.ephemera$maxZ = z + (double) halfW;
		this.ephemera$bbSync = true;
		this.ephemera$bbDirty = true;
	}

	/**
	 * @author Ephemera
	 * @reason Resizes primitive bounds bit-identically to vanilla without allocating an {@code AABB}.
	 */
	@Overwrite
	protected void setSize(float width, float height) {
		if (width != this.bbWidth || height != this.bbHeight) {
			this.bbWidth = width;
			this.bbHeight = height;
			ephemera$ensureBoxSynced();
			double newMinX = (this.ephemera$minX + this.ephemera$maxX - (double) width) / 2.0;
			double newMinZ = (this.ephemera$minZ + this.ephemera$maxZ - (double) width) / 2.0;
			this.ephemera$minX = newMinX;
			this.ephemera$minZ = newMinZ;
			this.ephemera$maxX = newMinX + (double) this.bbWidth;
			this.ephemera$maxY = this.ephemera$minY + (double) this.bbHeight;
			this.ephemera$maxZ = newMinZ + (double) this.bbWidth;
			this.ephemera$bbDirty = true;
		}
	}

	/**
	 * @author Ephemera
	 * @reason Materializes {@code bb} lazily from the primitive bounds only when requested.
	 */
	@Overwrite
	public AABB getBoundingBox() {
		if (this.ephemera$bbDirty) {
			this.bb = new AABB(
				this.ephemera$minX, this.ephemera$minY, this.ephemera$minZ,
				this.ephemera$maxX, this.ephemera$maxY, this.ephemera$maxZ
			);
			this.ephemera$bbDirty = false;
		}
		return this.bb;
	}

	/**
	 * @author Ephemera
	 * @reason Keeps primitive bounds synchronized when vanilla or a mod installs a custom {@code AABB}.
	 */
	@Overwrite
	public void setBoundingBox(AABB bb) {
		this.bb = bb;
		this.ephemera$minX = bb.minX;
		this.ephemera$minY = bb.minY;
		this.ephemera$minZ = bb.minZ;
		this.ephemera$maxX = bb.maxX;
		this.ephemera$maxY = bb.maxY;
		this.ephemera$maxZ = bb.maxZ;
		this.ephemera$bbSync = true;
		this.ephemera$bbDirty = false;
	}

	/**
	 * @author Ephemera
	 * @reason Computes {@code (x, y, z)} directly from primitive bounds without materializing {@code bb}.
	 */
	@Overwrite
	protected void setLocationFromBoundingbox() {
		ephemera$ensureBoxSynced();
		this.x = (this.ephemera$minX + this.ephemera$maxX) / 2.0;
		this.y = this.ephemera$minY;
		this.z = (this.ephemera$minZ + this.ephemera$maxZ) / 2.0;
	}

	/**
	 * @author Ephemera
	 * @reason Zero-alloc fast collision path with exact vanilla fallback, removing per-call
	 *         {@code CallbackInfo} and {@code AABB} allocations on every particle tick.
	 */
	@Overwrite
	public void move(double xa, double ya, double za) {
		if (FastParticleMove.tryMove(this, xa, ya, za, MAXIMUM_COLLISION_VELOCITY_SQUARED)) {
			return;
		}
		if (this.stoppedByCollision) {
			return;
		}
		double origXa = xa;
		double origYa = ya;
		double origZa = za;
		if (this.hasPhysics && (xa != 0.0 || ya != 0.0 || za != 0.0)
				&& xa * xa + ya * ya + za * za < MAXIMUM_COLLISION_VELOCITY_SQUARED) {
			Vec3 moved = Entity.collideBoundingBox(
				CollisionContext.positionContext(this.y),
				new Vec3(xa, ya, za),
				this.getBoundingBox(),
				this.level,
				List.of()
			);
			xa = moved.x;
			ya = moved.y;
			za = moved.z;
		}
		if (xa != 0.0 || ya != 0.0 || za != 0.0) {
			ephemera$shiftBoundingBox(xa, ya, za);
		}
		if (Math.abs(origYa) >= 1.0E-5F && Math.abs(ya) < 1.0E-5F) {
			this.stoppedByCollision = true;
		}
		this.onGround = origYa != ya && origYa < 0.0;
		if (origXa != xa) {
			this.xd = 0.0;
		}
		if (origZa != za) {
			this.zd = 0.0;
		}
	}

	@Override
	public void ephemera$ensureBoxSynced() {
		if (!this.ephemera$bbSync) {
			AABB box = this.bb;
			this.ephemera$minX = box.minX;
			this.ephemera$minY = box.minY;
			this.ephemera$minZ = box.minZ;
			this.ephemera$maxX = box.maxX;
			this.ephemera$maxY = box.maxY;
			this.ephemera$maxZ = box.maxZ;
			this.ephemera$bbSync = true;
		}
	}

	@Override
	public void ephemera$shiftBoundingBox(double dx, double dy, double dz) {
		ephemera$ensureBoxSynced();
		this.ephemera$minX += dx;
		this.ephemera$minY += dy;
		this.ephemera$minZ += dz;
		this.ephemera$maxX += dx;
		this.ephemera$maxY += dy;
		this.ephemera$maxZ += dz;
		this.ephemera$bbDirty = true;
		this.x = (this.ephemera$minX + this.ephemera$maxX) / 2.0;
		this.y = this.ephemera$minY;
		this.z = (this.ephemera$minZ + this.ephemera$maxZ) / 2.0;
	}

	@Override public ClientLevel ephemera$moveLevel() { return this.level; }
	@Override public boolean ephemera$hasPhysics() { return this.hasPhysics; }
	@Override public boolean ephemera$stoppedByCollision() { return this.stoppedByCollision; }
	@Override public void ephemera$setStoppedByCollision(boolean stopped) { this.stoppedByCollision = stopped; }
	@Override public void ephemera$setOnGround(boolean onGround) { this.onGround = onGround; }
	@Override public void ephemera$zeroXd() { this.xd = 0.0; }
	@Override public void ephemera$zeroZd() { this.zd = 0.0; }
	@Override public AABB ephemera$getBoundingBox() { return this.getBoundingBox(); }
	@Override public void ephemera$setBoundingBox(AABB bb) { this.setBoundingBox(bb); }
	@Override public void ephemera$setLocationFromBoundingbox() { this.setLocationFromBoundingbox(); }
	@Override public double ephemera$minX() { return this.ephemera$minX; }
	@Override public double ephemera$minY() { return this.ephemera$minY; }
	@Override public double ephemera$minZ() { return this.ephemera$minZ; }
	@Override public double ephemera$maxX() { return this.ephemera$maxX; }
	@Override public double ephemera$maxY() { return this.ephemera$maxY; }
	@Override public double ephemera$maxZ() { return this.ephemera$maxZ; }
}
