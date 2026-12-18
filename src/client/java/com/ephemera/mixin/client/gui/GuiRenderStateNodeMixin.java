package com.ephemera.mixin.client.gui;

import com.ephemera.core.gui.IndexedRectList;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiLayerIndex;
import com.ephemera.render.gui.GuiRenderStateNodeAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.client.renderer.state.gui.ScreenArea;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Creates the lazily allocated per-layer lists that {@code GuiRenderState.hasIntersection} scans
 * (elements, items, text, picture-in-picture) as pooled {@link IndexedRectList}s, feeds bounds
 * directly on append without lambda dispatch, and exposes fast direct node traversal & intersection
 * via {@link GuiRenderStateNodeAccess}.
 */
@Mixin(targets = "net.minecraft.client.renderer.state.gui.GuiRenderState$Node")
abstract class GuiRenderStateNodeMixin implements GuiRenderStateNodeAccess {
	@Unique private static final MethodHandle EPHEMERA$UP_GETTER = ephemera$resolveNodeGetter("up");
	@Unique private static final MethodHandle EPHEMERA$PARENT_GETTER = ephemera$resolveNodeGetter("parent");

	@Shadow public List<GuiElementRenderState> elementStates;
	@Shadow public List<GuiElementRenderState> glyphStates;
	@Shadow public List<GuiItemRenderState> itemStates;
	@Shadow public List<GuiTextRenderState> textStates;
	@Shadow public List<PictureInPictureRenderState> picturesInPictureStates;

	@Unique private GuiLayerIndex ephemera$owner;

	@Override
	public void ephemera$bindLayerIndex(GuiLayerIndex index) {
		this.ephemera$owner = index;
	}

	@Unique
	private static MethodHandle ephemera$resolveNodeGetter(String fieldName) {
		try {
			Class<?> nodeClass = Class.forName("net.minecraft.client.renderer.state.gui.GuiRenderState$Node");
			return MethodHandles.lookup()
				.findGetter(nodeClass, fieldName, nodeClass)
				.asType(MethodType.methodType(Object.class, Object.class));
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	@WrapOperation(
		method = {"addItem", "addText", "addPicturesInPictureState", "addGuiElement"},
		at = @At(value = "NEW", target = "java/util/ArrayList")
	)
	private ArrayList ephemera$indexedLayerList(Operation<ArrayList> original) {
		if (ephemera$owner != null && GuiFeatures.get().layerIndexing) {
			return ephemera$owner.borrowList();
		}
		return original.call();
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	@Redirect(
		method = {"addItem", "addText", "addPicturesInPictureState", "addGuiElement"},
		at = @At(value = "INVOKE", target = "Ljava/util/List;add(Ljava/lang/Object;)Z")
	)
	private boolean ephemera$addAreaDirect(List list, Object element) {
		if (list instanceof IndexedRectList indexed && element instanceof ScreenArea area) {
			ScreenRectangle bounds = area.bounds();
			if (bounds != null) {
				return indexed.addWithBounds(element, bounds.left(), bounds.top(), bounds.right(), bounds.bottom());
			}
			return indexed.addNoBounds(element);
		}
		return list.add(element);
	}

	@SuppressWarnings("rawtypes")
	@WrapOperation(
		method = "addGlyph",
		at = @At(value = "NEW", target = "java/util/ArrayList")
	)
	private ArrayList ephemera$pooledGlyphList(Operation<ArrayList> original) {
		if (ephemera$owner != null && GuiFeatures.get().layerIndexing) {
			return ephemera$owner.borrowGlyphList();
		}
		return original.call();
	}

	@Unique
	private static boolean ephemera$listIntersects(
		List<? extends ScreenArea> list, int left, int top, int right, int bottom, GuiLayerIndex fallbackIndex
	) {
		if (list instanceof IndexedRectList<?> indexed) {
			return indexed.intersectsAny(left, top, right, bottom);
		}
		return fallbackIndex.intersects(left, top, right, bottom, list);
	}

	@Override
	public boolean ephemera$intersectsNode(int left, int top, int right, int bottom, GuiLayerIndex fallbackIndex) {
		List<GuiElementRenderState> elems = this.elementStates;
		if (elems != null && ephemera$listIntersects(elems, left, top, right, bottom, fallbackIndex)) {
			return true;
		}
		List<GuiItemRenderState> items = this.itemStates;
		if (items != null && ephemera$listIntersects(items, left, top, right, bottom, fallbackIndex)) {
			return true;
		}
		List<GuiTextRenderState> texts = this.textStates;
		if (texts != null && ephemera$listIntersects(texts, left, top, right, bottom, fallbackIndex)) {
			return true;
		}
		List<PictureInPictureRenderState> pips = this.picturesInPictureStates;
		return pips != null && ephemera$listIntersects(pips, left, top, right, bottom, fallbackIndex);
	}

	@Override
	public Object ephemera$up() {
		try {
			return EPHEMERA$UP_GETTER.invokeExact((Object) this);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	@Override
	public Object ephemera$parent() {
		try {
			return EPHEMERA$PARENT_GETTER.invokeExact((Object) this);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	@Override public List<GuiElementRenderState> ephemera$elementStates() { return this.elementStates; }
	@Override public List<GuiElementRenderState> ephemera$glyphStates() { return this.glyphStates; }
	@Override public List<GuiItemRenderState> ephemera$itemStates() { return this.itemStates; }
	@Override public List<GuiTextRenderState> ephemera$textStates() { return this.textStates; }
	@Override public List<PictureInPictureRenderState> ephemera$picturesInPictureStates() { return this.picturesInPictureStates; }
}
