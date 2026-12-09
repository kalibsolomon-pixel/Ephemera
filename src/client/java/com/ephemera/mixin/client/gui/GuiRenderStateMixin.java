package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiLayerIndex;
import com.ephemera.render.gui.GuiRenderStateAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.state.gui.ScreenArea;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces the cancellable {@code @Inject(HEAD)} on {@code hasIntersection} with {@code @WrapOperation}
 * at its 4 call sites inside {@code navigateToAboveHighestElementWithIntersectingBounds} (zero
 * {@code CallbackInfoReturnable} allocation when {@code layerIndexing} is enabled), exposes stratum
 * metadata for retained static-frame GUI replay, and backs {@code itemModelIdentities} with an
 * open-addressing set to drop {@code HashSet}'s per-add {@code HashMap$Node} churn.
 */
@Mixin(GuiRenderState.class)
abstract class GuiRenderStateMixin implements GuiRenderStateAccess {
	@Shadow @Final private List<?> strata;
	@Shadow private int firstStratumAfterBlur;
	@Shadow @Final @Mutable private Set<Object> itemModelIdentities;

	@Unique private final GuiLayerIndex ephemera$layerIndex = new GuiLayerIndex();

	@WrapOperation(
		method = "navigateToAboveHighestElementWithIntersectingBounds",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/state/gui/GuiRenderState;hasIntersection(Lnet/minecraft/client/gui/navigation/ScreenRectangle;Ljava/util/List;)Z"
		),
		require = 4
	)
	private boolean ephemera$indexedIntersection(
		GuiRenderState instance,
		ScreenRectangle bounds,
		List<? extends ScreenArea> areas,
		Operation<Boolean> original
	) {
		if (GuiFeatures.get().layerIndexing) {
			return ephemera$layerIndex.intersects(bounds, areas);
		}
		return original.call(instance, bounds, areas);
	}

	/**
	 * Stores an {@link ObjectOpenHashSet} in place of the constructor's {@code HashSet}. In MC 26.2
	 * and 26.3 the set is only filled by {@code addItem}, cleared by {@code reset}, and read through
	 * {@code isEmpty}/{@code size} and the item atlas's order-independent Guava
	 * {@code Sets.union}/{@code intersection} sizing, all identical for both sets (nulls included).
	 * A {@code NEW HashSet} redirect cannot do this: Mixin pins its return type to {@code HashSet}.
	 */
	@Redirect(
		method = "<init>",
		at = @At(
			value = "FIELD",
			target = "Lnet/minecraft/client/renderer/state/gui/GuiRenderState;itemModelIdentities:Ljava/util/Set;",
			opcode = 181 /* PUTFIELD */
		),
		require = 1
	)
	private void ephemera$openItemModelIdentities(GuiRenderState self, Set<Object> vanillaSet) {
		this.itemModelIdentities = new ObjectOpenHashSet<>();
	}

	@Inject(method = "reset", at = @At("HEAD"))
	private void ephemera$resetLayerIndex(CallbackInfo ci) {
		ephemera$layerIndex.clear();
	}

	@Override
	public List<?> ephemera$strata() {
		return this.strata;
	}

	@Override
	public int ephemera$firstStratumAfterBlur() {
		return this.firstStratumAfterBlur;
	}
}
