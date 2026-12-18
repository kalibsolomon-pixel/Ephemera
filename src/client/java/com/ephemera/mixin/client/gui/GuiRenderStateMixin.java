package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiElementOrder;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiLayerIndex;
import com.ephemera.render.gui.GuiRenderStateAccess;
import com.ephemera.render.gui.GuiRenderStateNodeAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.state.gui.ScreenArea;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces vanilla's repeated top-walk and 4-list linear intersection scans in
 * {@code navigateToAboveHighestElementWithIntersectingBounds} with O(1) stratum-top tracking and
 * direct {@link GuiRenderStateNodeAccess#ephemera$intersectsNode} dispatch (zero {@code CallbackInfo}
 * or per-list {@code @WrapOperation} overhead), dispatches {@link GuiElementOrder#sort(List)} on
 * layer element lists, exposes stratum metadata for retained static-frame GUI replay, and backs
 * {@code itemModelIdentities} with an open-addressing set to drop {@code HashSet}'s per-add
 * {@code HashMap$Node} churn.
 */
@Mixin(GuiRenderState.class)
abstract class GuiRenderStateMixin implements GuiRenderStateAccess {
	@Unique private static final MethodHandle EPHEMERA$CURRENT_GETTER = ephemera$resolveCurrentGetter();
	@Unique private static final MethodHandle EPHEMERA$CURRENT_SETTER = ephemera$resolveCurrentSetter();

	@Shadow @Final private List<?> strata;
	@Shadow private int firstStratumAfterBlur;
	@Shadow @Final @Mutable private Set<Object> itemModelIdentities;

	@Shadow public abstract void up();
	@Shadow protected abstract boolean hasIntersection(ScreenRectangle bounds, List<? extends ScreenArea> areas);

	@Unique private final GuiLayerIndex ephemera$layerIndex = new GuiLayerIndex();
	@Unique private Object ephemera$stratumTop;
	@Unique private int ephemera$stratumCount;

	@Unique
	private static MethodHandle ephemera$resolveCurrentGetter() {
		try {
			Class<?> nodeClass = Class.forName("net.minecraft.client.renderer.state.gui.GuiRenderState$Node");
			return MethodHandles.lookup()
				.findGetter(GuiRenderState.class, "current", nodeClass)
				.asType(MethodType.methodType(Object.class, Object.class));
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	@Unique
	private static MethodHandle ephemera$resolveCurrentSetter() {
		try {
			Class<?> nodeClass = Class.forName("net.minecraft.client.renderer.state.gui.GuiRenderState$Node");
			return MethodHandles.lookup()
				.findSetter(GuiRenderState.class, "current", nodeClass)
				.asType(MethodType.methodType(void.class, Object.class, Object.class));
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	@Unique
	private Object ephemera$getCurrent() {
		try {
			return EPHEMERA$CURRENT_GETTER.invokeExact((Object) this);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	@Unique
	private void ephemera$setCurrent(Object node) {
		try {
			EPHEMERA$CURRENT_SETTER.invokeExact((Object) this, node);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	@Inject(method = "nextStratum", at = @At("TAIL"))
	private void ephemera$trackNewStratumTop(CallbackInfo ci) {
		this.ephemera$stratumTop = ephemera$getCurrent();
		if (this.ephemera$stratumTop instanceof GuiRenderStateNodeAccess node) {
			node.ephemera$bindLayerIndex(this.ephemera$layerIndex);
		}
		this.ephemera$stratumCount = this.strata.size();
	}

	@Inject(method = "up", at = @At("TAIL"))
	private void ephemera$trackStratumUp(CallbackInfo ci) {
		Object cur = ephemera$getCurrent();
		if (cur instanceof GuiRenderStateNodeAccess acc && acc.ephemera$up() == null) {
			acc.ephemera$bindLayerIndex(this.ephemera$layerIndex);
			this.ephemera$stratumTop = cur;
			this.ephemera$stratumCount = this.strata.size();
		}
	}

	/**
	 * @author Ephemera
	 * @reason Replaces vanilla's repeated top-walk and 4-list linear intersection scans with O(1)
	 *         stratum-top tracking and indexed bounds checks while eliminating MixinExtras
	 *         {@code @WrapMethod} {@code Operation} lambda allocations on every GUI element.
	 */
	@Overwrite
	private void navigateToAboveHighestElementWithIntersectingBounds(ScreenRectangle bounds) {
		int strataSize = this.strata.size();
		if (strataSize == 0) {
			return;
		}
		if (bounds == null || !GuiFeatures.get().layerIndexing) {
			ephemera$navigateVanilla(bounds, strataSize);
			return;
		}
		Object nodeObj = (strataSize == this.ephemera$stratumCount) ? this.ephemera$stratumTop : null;
		if (nodeObj == null) {
			nodeObj = this.strata.get(strataSize - 1);
		}
		if (!(nodeObj instanceof GuiRenderStateNodeAccess node)) {
			ephemera$navigateVanilla(bounds, strataSize);
			return;
		}
		Object nextUp;
		while ((nextUp = node.ephemera$up()) != null) {
			node = (GuiRenderStateNodeAccess) nextUp;
		}
		this.ephemera$stratumTop = node;
		this.ephemera$stratumCount = strataSize;

		int left = bounds.left();
		int top = bounds.top();
		int right = bounds.right();
		int bottom = bounds.bottom();
		GuiLayerIndex fallback = this.ephemera$layerIndex;
		boolean found;
		while (true) {
			found = node.ephemera$intersectsNode(left, top, right, bottom, fallback);
			if (found) {
				break;
			}
			Object parent = node.ephemera$parent();
			if (parent == null) {
				break;
			}
			node = (GuiRenderStateNodeAccess) parent;
		}
		ephemera$setCurrent(node);
		if (found) {
			this.up();
		}
	}

	@Unique
	private void ephemera$navigateVanilla(ScreenRectangle bounds, int strataSize) {
		Object nodeObj = this.strata.get(strataSize - 1);
		if (!(nodeObj instanceof GuiRenderStateNodeAccess node)) {
			return;
		}
		Object nextUp;
		while ((nextUp = node.ephemera$up()) != null) {
			node = (GuiRenderStateNodeAccess) nextUp;
		}
		boolean found = false;
		while (!found) {
			found = this.hasIntersection(bounds, node.ephemera$elementStates())
				|| this.hasIntersection(bounds, node.ephemera$itemStates())
				|| this.hasIntersection(bounds, node.ephemera$textStates())
				|| this.hasIntersection(bounds, node.ephemera$picturesInPictureStates());
			if (!found) {
				Object parent = node.ephemera$parent();
				if (parent == null) {
					break;
				}
				node = (GuiRenderStateNodeAccess) parent;
			}
		}
		ephemera$setCurrent(node);
		if (found) {
			this.up();
		}
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	@WrapOperation(
		method = "lambda$sortElements$0",
		at = @At(value = "INVOKE", target = "Ljava/util/List;sort(Ljava/util/Comparator;)V"),
		require = 1
	)
	private static void ephemera$fastSortElements(
		List list,
		Comparator comparator,
		Operation<Void> original
	) {
		if (comparator == GuiElementOrder.INSTANCE) {
			GuiElementOrder.sort((List<GuiElementRenderState>) list);
			return;
		}
		original.call(list, comparator);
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
		this.ephemera$stratumTop = null;
		this.ephemera$stratumCount = 0;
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
