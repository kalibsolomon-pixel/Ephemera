package com.ephemera.render.culling;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.phys.AABB;

/** Duck interface on {@code Particle} allowing {@link FastParticleMove} to stay static and inlineable. */
public interface ParticleMoveAccess {
	ClientLevel ephemera$moveLevel();
	boolean ephemera$hasPhysics();
	boolean ephemera$stoppedByCollision();
	void ephemera$setStoppedByCollision(boolean stopped);
	void ephemera$setOnGround(boolean onGround);
	void ephemera$zeroXd();
	void ephemera$zeroZd();
	AABB ephemera$getBoundingBox();
	void ephemera$setBoundingBox(AABB bb);
	void ephemera$setLocationFromBoundingbox();
}
