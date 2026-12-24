package com.ephemera.mixin.common;

import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Eliminates repeated {@code Object2ObjectOpenHashMap} lookups and {@code computeIfAbsent} lambda
 * overhead on hot per-entity attribute queries during rendering and ticking (especially
 * {@link Attributes#SCALE} in {@code LivingEntity#getScale()}, which is queried for every visible
 * entity on every frame).
 *
 * <p>When no custom {@code AttributeInstance} exists yet for {@code Attributes.SCALE}, the default
 * value from the immutable {@code AttributeSupplier} is cached directly; the instant any code
 * creates an {@code AttributeInstance} via {@link AttributeMap#getInstance(Holder)}, the cached
 * instance pointer takes over so live base/modifier changes are always reflected immediately.
 */
@Mixin(AttributeMap.class)
abstract class AttributeMapFastMixin {
	@Shadow @Final private Map<Holder<Attribute>, AttributeInstance> attributes;
	@Shadow @Final private AttributeSupplier supplier;

	@Unique private AttributeInstance ephemera$scaleInst;
	@Unique private double ephemera$scaleDefault;
	@Unique private boolean ephemera$scaleDefaultInit;

	@Inject(method = "getInstance", at = @At("HEAD"), cancellable = true)
	private void ephemera$fastGetExistingInstance(Holder<Attribute> holder, CallbackInfoReturnable<AttributeInstance> cir) {
		if (holder == Attributes.SCALE) {
			AttributeInstance cached = this.ephemera$scaleInst;
			if (cached != null) {
				cir.setReturnValue(cached);
				return;
			}
		}
		AttributeInstance existing = this.attributes.get(holder);
		if (existing != null) {
			if (holder == Attributes.SCALE) {
				this.ephemera$scaleInst = existing;
			}
			cir.setReturnValue(existing);
		}
	}

	@Inject(method = "getInstance", at = @At("RETURN"))
	private void ephemera$recordScaleInstance(Holder<Attribute> holder, CallbackInfoReturnable<AttributeInstance> cir) {
		if (holder == Attributes.SCALE) {
			AttributeInstance inst = cir.getReturnValue();
			if (inst != null) {
				this.ephemera$scaleInst = inst;
			}
		}
	}

	@Inject(method = "getValue", at = @At("HEAD"), cancellable = true)
	private void ephemera$fastGetScaleValue(Holder<Attribute> holder, CallbackInfoReturnable<Double> cir) {
		if (holder != Attributes.SCALE) {
			return;
		}
		AttributeInstance inst = this.ephemera$scaleInst;
		if (inst != null) {
			cir.setReturnValue(inst.getValue());
			return;
		}
		if (!this.ephemera$scaleDefaultInit) {
			AttributeInstance found = this.attributes.get(holder);
			if (found != null) {
				this.ephemera$scaleInst = found;
				cir.setReturnValue(found.getValue());
				return;
			}
			this.ephemera$scaleDefault = this.supplier.getValue(holder);
			this.ephemera$scaleDefaultInit = true;
		}
		cir.setReturnValue(this.ephemera$scaleDefault);
	}
}
