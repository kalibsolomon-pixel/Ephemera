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
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Eliminates repeated {@code Object2ObjectOpenHashMap} lookups and {@code computeIfAbsent} lambda
 * overhead on hot per-entity {@link Attributes#SCALE} queries during rendering and ticking on
 * OpenGL-only releases (26.1.2 and 1.21.11).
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
		AttributeInstance inst = cir.getReturnValue();
		if (inst != null && holder == Attributes.SCALE) {
			this.ephemera$scaleInst = inst;
		}
	}

	/**
	 * @author Ephemera
	 * @reason Zero-boxing fast path for {@link Attributes#SCALE} avoiding {@code CallbackInfoReturnable<Double>}
	 *         boxing and {@code Object2ObjectOpenHashMap.get} on every visible living entity every frame.
	 */
	@Overwrite
	public double getValue(Holder<Attribute> holder) {
		if (holder == Attributes.SCALE) {
			AttributeInstance inst = this.ephemera$scaleInst;
			if (inst != null) {
				return inst.getValue();
			}
			if (!this.ephemera$scaleDefaultInit) {
				AttributeInstance found = this.attributes.get(holder);
				if (found != null) {
					this.ephemera$scaleInst = found;
					return found.getValue();
				}
				this.ephemera$scaleDefault = this.supplier.getValue(holder);
				this.ephemera$scaleDefaultInit = true;
			}
			return this.ephemera$scaleDefault;
		}
		AttributeInstance inst = this.attributes.get(holder);
		return inst != null ? inst.getValue() : this.supplier.getValue(holder);
	}
}
