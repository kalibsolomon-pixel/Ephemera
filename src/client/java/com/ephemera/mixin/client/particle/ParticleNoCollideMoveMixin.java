package com.ephemera.mixin.client.particle;

import com.ephemera.render.culling.ParticleMoveAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.particle.EndRodParticle;
import net.minecraft.client.particle.FlameParticle;
import net.minecraft.client.particle.FlyTowardsPositionParticle;
import net.minecraft.client.particle.PortalParticle;
import net.minecraft.client.particle.SuspendedTownParticle;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Eliminates per-tick {@code AABB.move} allocations (~8.3 MB / 6 s in {@code dense_world_crowd})
 * in the five vanilla no-collision particle subclasses whose {@code move(double, double, double)}
 * solely executes {@code setBoundingBox(getBoundingBox().move(xa, ya, za)); setLocationFromBoundingbox();}.
 *
 * <p>Uses {@code @WrapMethod} (legal on multi-target mixins, zero allocation on the fast path
 * because {@code original.call} is bypassed whenever {@link ParticleMoveAccess} is present).
 */
@Mixin({
	FlameParticle.class,
	PortalParticle.class,
	SuspendedTownParticle.class,
	EndRodParticle.class,
	FlyTowardsPositionParticle.class
})
abstract class ParticleNoCollideMoveMixin {
	@WrapMethod(method = "move")
	private void ephemera$fastShiftNoCollide(double xa, double ya, double za, Operation<Void> original) {
		if ((Object) this instanceof ParticleMoveAccess access) {
			access.ephemera$shiftBoundingBox(xa, ya, za);
			return;
		}
		original.call(xa, ya, za);
	}
}
