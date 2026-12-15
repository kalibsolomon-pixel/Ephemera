package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiPatchSnapshot;
import net.minecraft.core.component.PatchedDataComponentMap;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Serves {@link ItemStack#isDamageableItem()}, {@link ItemStack#isDamaged()}, and
 * {@link ItemStack#getMaxDamage()} from the per-map durability cache in
 * {@code PatchedDataComponentMapMixin}.
 *
 * <p>Vanilla GUI rendering invokes {@code ItemStack.isBarVisible()} -> {@code isDamaged()} ->
 * {@code isDamageableItem()} on every hotbar, armor, inventory, and chest slot on every frame,
 * triggering up to 5 hash-map component lookups per slot (~1.6% of total render-thread CPU in
 * inventory/HUD workloads). Caching on {@code PatchedDataComponentMap} (invalidated on every
 * mutation in {@code ensureMapOwnership}) collapses this to a single byte flag load.
 */
@Mixin(ItemStack.class)
abstract class ItemStackDurabilityFastMixin {
	@Shadow @Final PatchedDataComponentMap components;
	@Shadow public abstract boolean isEmpty();

	/**
	 * @author Ephemera
	 * @reason Single cached flag read replaces 3 component hash lookups per slot per frame.
	 */
	@Overwrite
	public boolean isDamageableItem() {
		if (this.isEmpty()) {
			return false;
		}
		return ((GuiPatchSnapshot) (Object) this.components).ephemera$isDamageable();
	}

	/**
	 * @author Ephemera
	 * @reason Single cached flag read replaces up to 5 component hash lookups per slot per frame.
	 */
	@Overwrite
	public boolean isDamaged() {
		if (this.isEmpty()) {
			return false;
		}
		return ((GuiPatchSnapshot) (Object) this.components).ephemera$isDamaged();
	}

	/**
	 * @author Ephemera
	 * @reason Cached primitive int read avoids hash lookup + Integer unboxing on every HUD/durability check.
	 */
	@Overwrite
	public int getMaxDamage() {
		if (this.isEmpty()) {
			return 0;
		}
		return ((GuiPatchSnapshot) (Object) this.components).ephemera$getMaxDamage();
	}
}
