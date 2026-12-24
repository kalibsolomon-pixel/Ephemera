package com.ephemera.mixin.client.culling;

import net.minecraft.client.model.EntityModel;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.MobRenderer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.world.entity.Mob;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * Evaluates the cheap mob-local name checks ({@code mob.shouldShowName()} and
 * {@code mob == crosshairPickEntity && mob.hasCustomName()}) BEFORE delegating to
 * {@code LivingEntityRenderer.shouldShowName} (which queries {@code Minecraft.getInstance().player},
 * {@code isInvisibleTo}, and both entities' scoreboard teams on every visible mob every frame).
 *
 * <p>Because {@code LivingEntityRenderer.shouldShowName} is pure, short-circuiting when the
 * right-hand side of vanilla's {@code &&} is false produces bit-identical results while skipping
 * team/invisibility checks for all unnamed mobs.
 */
@Mixin(MobRenderer.class)
abstract class MobRendererNameTagFastMixin<T extends Mob, S extends LivingEntityRenderState, M extends EntityModel<? super S>>
		extends LivingEntityRenderer<T, S, M> {
	protected MobRendererNameTagFastMixin(EntityRendererProvider.Context context, M model, float shadowRadius) {
		super(context, model, shadowRadius);
	}

	/**
	 * @author Ephemera
	 * @reason Short-circuits unnamed mobs before invoking team/visibility lookups in super.shouldShowName.
	 */
	@Overwrite
	protected boolean shouldShowName(T mob, double distanceToCameraSq) {
		if (!mob.shouldShowName() && (mob != this.entityRenderDispatcher.crosshairPickEntity || !mob.hasCustomName())) {
			return false;
		}
		return super.shouldShowName(mob, distanceToCameraSq);
	}
}
