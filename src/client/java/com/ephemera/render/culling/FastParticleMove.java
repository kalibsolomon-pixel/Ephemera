package com.ephemera.render.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.engine.common.FastCubeCollision;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.phys.AABB;

/**
 * Static helper for {@code ParticleMoveFastMixin} so the cancellable HEAD handler stays 2 lines
 * and HotSpot C2 can inline and scalar-replace the {@code CallbackInfo} allocation per particle tick.
 */
public final class FastParticleMove {
	private FastParticleMove() {}

	public static boolean tryMove(ParticleMoveAccess p, double dx, double dy, double dz, double maxVelSq) {
		if (p.ephemera$stoppedByCollision() || !p.ephemera$hasPhysics() || !EphemeraCommon.config().engineFastCollisions) {
			return false;
		}
		if (dx == 0.0 && dy == 0.0 && dz == 0.0) {
			return false;
		}
		if (dx * dx + dy * dy + dz * dz >= maxVelSq) {
			return false;
		}
		ClientLevel lvl = p.ephemera$moveLevel();
		if (lvl == null) {
			return false;
		}
		AABB bb = p.ephemera$getBoundingBox();
		double[] out = FastCubeCollision.scratchOut();
		if (!FastCubeCollision.tryCollide(lvl, null, bb, dx, dy, dz, out)) {
			return false;
		}

		double rx = out[0];
		double ry = out[1];
		double rz = out[2];
		if (rx != 0.0 || ry != 0.0 || rz != 0.0) {
			p.ephemera$setBoundingBox(bb.move(rx, ry, rz));
			p.ephemera$setLocationFromBoundingbox();
		}
		if (Math.abs(dy) >= 9.999999747378752E-6 && Math.abs(ry) < 9.999999747378752E-6) {
			p.ephemera$setStoppedByCollision(true);
		}
		p.ephemera$setOnGround(dy != ry && dy < 0.0);
		if (dx != rx) {
			p.ephemera$zeroXd();
		}
		if (dz != rz) {
			p.ephemera$zeroZd();
		}
		return true;
	}
}
