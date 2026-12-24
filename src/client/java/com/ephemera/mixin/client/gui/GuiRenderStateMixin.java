package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiElementOrder;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiLayerIndex;
import com.ephemera.render.gui.GuiNodePool;
import com.ephemera.render.gui.GuiRenderStateAccess;
import com.ephemera.render.gui.GuiRenderStateNodeAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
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
	@Shadow private GuiRenderState.Node current;
	@Unique private static final boolean EPHEMERA$POOL_SAFE = GuiNodePool.safeLayout(GuiRenderState.Node.class);
	@Unique private final GuiNodePool<GuiRenderState.Node> ephemera$nodes = new GuiNodePool<>();

	@Shadow @Final private List<?> strata;
	@Shadow private int firstStratumAfterBlur;
	@Shadow private ScreenRectangle lastElementBounds;
	@Shadow @Final @Mutable private Set<Object> itemModelIdentities;

	@Shadow public abstract void up();
	@Shadow protected abstract boolean hasIntersection(ScreenRectangle bounds, List<? extends ScreenArea> areas);

	@Unique private final GuiLayerIndex ephemera$layerIndex = new GuiLayerIndex();
	@Unique private Object ephemera$stratumTop;
	@Unique private int ephemera$stratumCount;

	@Redirect(method = {"nextStratum", "up"}, at = @At(value = "NEW",
		target = "(Lnet/minecraft/client/renderer/state/gui/GuiRenderState$Node;)Lnet/minecraft/client/renderer/state/gui/GuiRenderState$Node;"))
	private GuiRenderState.Node ephemera$acquireNode(GuiRenderState.Node parent) {
		GuiRenderState.Node node = EPHEMERA$POOL_SAFE ? ephemera$nodes.take(parent) : null;
		if (node == null) node = new GuiRenderState.Node(parent);
		if (node instanceof GuiRenderStateNodeAccess access) {
			access.ephemera$bindLayerIndex(ephemera$layerIndex);
		}
		// Only a new link changes the top. nextStratum appends the root just after NEW.
		ephemera$stratumTop = node;
		ephemera$stratumCount = strata.size() + (parent == null ? 1 : 0);
		return node;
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
		this.current = (GuiRenderState.Node) node;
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
		this.current = (GuiRenderState.Node) node;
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
		if (EPHEMERA$POOL_SAFE) {
			ephemera$nodes.beginRecycle();
			for (int i = 0, n = strata.size(); i < n; i++) {
				Object next = strata.get(i);
				GuiRenderState.Node parent = null;
				while (next instanceof GuiRenderState.Node node && node.getClass() == GuiRenderState.Node.class
						&& node.parent == parent && node instanceof GuiRenderStateNodeAccess access) {
					next = node.up;
					access.ephemera$resetNode();
					ephemera$nodes.recycle(parent, node);
					parent = node;
				}
			}
		}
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

	@Override
	public Object ephemera$current() {
		return this.current;
	}

	@Override
	public ScreenRectangle ephemera$lastElementBounds() {
		return this.lastElementBounds;
	}

	@Override
	public void ephemera$resume(Object node, ScreenRectangle lastBounds) {
		this.current = (GuiRenderState.Node) node;
		this.lastElementBounds = lastBounds;
	}
}
