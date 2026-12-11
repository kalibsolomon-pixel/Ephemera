package com.ephemera.mixin.client.particle;

import com.ephemera.render.culling.FastParticleMove;
import com.ephemera.render.culling.ParticleMoveAccess;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Zero-allocation full-cube + air/fluid collision fast path for {@link Particle#move}.
 *
 * <p>Uses a minimal 2-line static trampoline into {@link FastParticleMove#tryMove} so HotSpot C2
 * inlines the handler and scalar-replaces {@code CallbackInfo} on every particle tick.
 */
@Mixin(Particle.class)
abstract class ParticleMoveFastMixin implements ParticleMoveAccess {
	@Shadow @Final private static double MAXIMUM_COLLISION_VELOCITY_SQUARED;
	@Shadow @Final protected ClientLevel level;
	@Shadow protected boolean hasPhysics;
	@Shadow private boolean stoppedByCollision;
	@Shadow protected boolean onGround;
	@Shadow protected double xd;
	@Shadow protected double zd;
	@Shadow public abstract AABB getBoundingBox();
	@Shadow public abstract void setBoundingBox(AABB bb);
	@Shadow protected abstract void setLocationFromBoundingbox();

	@Inject(method = "move", at = @At("HEAD"), cancellable = true)
	private void ephemera$fastCubeMove(double dx, double dy, double dz, CallbackInfo ci) {
		if (FastParticleMove.tryMove(this, dx, dy, dz, MAXIMUM_COLLISION_VELOCITY_SQUARED)) {
			ci.cancel();
		}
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
}
