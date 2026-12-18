package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiPatchSnapshot;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.PatchedDataComponentMap;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PatchedDataComponentMap.class)
abstract class PatchedDataComponentMapMixin implements GuiPatchSnapshot {
	@Unique private static final byte EPHEMERA$FLAG_DURABILITY_VALID = 1;
	@Unique private static final byte EPHEMERA$FLAG_DAMAGEABLE = 2;
	@Unique private static final byte EPHEMERA$FLAG_DAMAGED = 4;
	@Unique private static final byte EPHEMERA$FLAG_LODESTONE_VALID = 8;
	@Unique private static final byte EPHEMERA$FLAG_HAS_LODESTONE = 16;

	@Shadow @Final private DataComponentMap prototype;
	@Shadow private Reference2ObjectMap<DataComponentType<?>, ?> patch;
	@Shadow private boolean copyOnWrite;
	@Shadow public abstract <T> @Nullable T get(DataComponentType<? extends T> type);

	@Unique private byte ephemera$fastFlags;
	@Unique private int ephemera$cachedMaxDamage;

	@Inject(method = "ensureMapOwnership", at = @At("HEAD"))
	private void ephemera$invalidateFastFlags(CallbackInfo ci) {
		this.ephemera$fastFlags = 0;
	}

	/**
	 * Skips {@code patch.get(type)} map lookup on the ~95% of stacks whose patch map is empty,
	 * while delegating non-empty patches to vanilla so both MC 26.2 ({@code Optional} patch values)
	 * and MC 26.3 (unwrapped patch values) work identically without version-specific casts.
	 */
	@WrapMethod(method = "get")
	private <T> @Nullable T ephemera$fastGetEmptyPatch(DataComponentType<? extends T> type, Operation<T> original) {
		if (this.patch.isEmpty()) {
			return this.prototype.get(type);
		}
		return original.call(type);
	}

	@Unique
	private byte ephemera$ensureDurabilityFlags() {
		byte flags = this.ephemera$fastFlags;
		if ((flags & EPHEMERA$FLAG_DURABILITY_VALID) != 0) {
			return flags;
		}
		Integer maxObj = this.get(DataComponents.MAX_DAMAGE);
		int maxDmg = maxObj != null ? maxObj : 0;
		this.ephemera$cachedMaxDamage = maxDmg;
		byte computed = (byte) ((flags & (EPHEMERA$FLAG_LODESTONE_VALID | EPHEMERA$FLAG_HAS_LODESTONE))
			| EPHEMERA$FLAG_DURABILITY_VALID);
		if (maxObj != null && this.get(DataComponents.UNBREAKABLE) == null) {
			Integer dmgObj = this.get(DataComponents.DAMAGE);
			if (dmgObj != null) {
				computed |= EPHEMERA$FLAG_DAMAGEABLE;
				if (Math.clamp(dmgObj, 0, maxDmg) > 0) {
					computed |= EPHEMERA$FLAG_DAMAGED;
				}
			}
		}
		this.ephemera$fastFlags = computed;
		return computed;
	}

	@Override
	public Object ephemera$patchToken() {
		return patch;
	}

	@Override
	public Object ephemera$armPatchToken() {
		copyOnWrite = true;
		return patch;
	}

	@Override
	public boolean ephemera$isDamageable() {
		return (ephemera$ensureDurabilityFlags() & EPHEMERA$FLAG_DAMAGEABLE) != 0;
	}

	@Override
	public boolean ephemera$isDamaged() {
		return (ephemera$ensureDurabilityFlags() & EPHEMERA$FLAG_DAMAGED) != 0;
	}

	@Override
	public int ephemera$getMaxDamage() {
		ephemera$ensureDurabilityFlags();
		return this.ephemera$cachedMaxDamage;
	}

	@Override
	public boolean ephemera$hasLodestoneTracker() {
		byte flags = this.ephemera$fastFlags;
		if ((flags & EPHEMERA$FLAG_LODESTONE_VALID) != 0) {
			return (flags & EPHEMERA$FLAG_HAS_LODESTONE) != 0;
		}
		boolean has = this.get(DataComponents.LODESTONE_TRACKER) != null;
		this.ephemera$fastFlags = (byte) (flags | EPHEMERA$FLAG_LODESTONE_VALID | (has ? EPHEMERA$FLAG_HAS_LODESTONE : 0));
		return has;
	}
}
