package com.ephemera.mixin.client.gui;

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
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Creates the lazily allocated per-layer lists that {@code GuiRenderState.hasIntersection} scans
 * (elements, items, text, picture-in-picture) as {@code IndexedRectList}s, and exposes the node's
 * fields via {@link GuiRenderStateNodeAccess} for retained static-frame GUI replay.
 */
@Mixin(targets = "net.minecraft.client.renderer.state.gui.GuiRenderState$Node")
abstract class GuiRenderStateNodeMixin implements GuiRenderStateNodeAccess {
	@Unique private static final MethodHandle EPHEMERA$UP_GETTER = ephemera$resolveUpGetter();

	@Shadow public List<GuiElementRenderState> elementStates;
	@Shadow public List<GuiElementRenderState> glyphStates;
	@Shadow public List<GuiItemRenderState> itemStates;
	@Shadow public List<GuiTextRenderState> textStates;
	@Shadow public List<PictureInPictureRenderState> picturesInPictureStates;

	@Unique
	private static MethodHandle ephemera$resolveUpGetter() {
		try {
			Class<?> nodeClass = Class.forName("net.minecraft.client.renderer.state.gui.GuiRenderState$Node");
			return MethodHandles.lookup()
				.findGetter(nodeClass, "up", nodeClass)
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
		if (GuiFeatures.get().layerIndexing) {
			return GuiLayerIndex.borrowList();
		}
		return original.call();
	}

	@Override
	public Object ephemera$up() {
		try {
			return EPHEMERA$UP_GETTER.invokeExact((Object) this);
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
