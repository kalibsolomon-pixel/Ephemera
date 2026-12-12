package com.ephemera.mixin.client.gui;

import com.ephemera.core.gui.ModelIdentityKey;
import com.ephemera.render.gui.GuiItemBakingManager;
import com.ephemera.render.gui.GuiRetainedFrameCache;
import com.ephemera.render.gui.GuiSlotLookup;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import net.minecraft.client.gui.render.DynamicAtlasAllocator;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.client.renderer.item.TrackingItemStackRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GuiItemAtlas.class)
abstract class GuiItemAtlasMixin {
	// SlotView's texture-view type moved packages in 26.3, so misses construct through a handle
	// typed with Object (as the cache compares it by identity only).
	@Unique private static final MethodHandle EPHEMERA$NEW_SLOT_VIEW = ephemera$resolveSlotViewConstructor();

	@Shadow @Final private int textureSize;
	@Shadow @Final private int slotTextureSize;

	// One SlotView per allocator slot, indexed y * slotsPerRow + x. A slot's coordinates are final
	// and so are the atlas texture view and sizes, so a slot's view never changes while the atlas
	// lives; the identity and UV checks on every hit only guard against that ever changing.
	@Unique private GuiItemAtlas.SlotView[] ephemera$slotViews;
	@Unique private DynamicAtlasAllocator.Slot ephemera$lastSlot;

	@Unique
	private static MethodHandle ephemera$resolveSlotViewConstructor() {
		try {
			Class<?> viewType = GuiItemAtlas.SlotView.class.getRecordComponents()[0].getType();
			return MethodHandles.publicLookup()
				.findConstructor(GuiItemAtlas.SlotView.class,
					MethodType.methodType(void.class, viewType, float.class, float.class, float.class, float.class))
				.asType(MethodType.methodType(GuiItemAtlas.SlotView.class,
					Object.class, float.class, float.class, float.class, float.class));
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	@WrapOperation(
		method = "getOrUpdate",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/DynamicAtlasAllocator;getOrAllocate(Ljava/lang/Object;Z)Lnet/minecraft/client/gui/render/DynamicAtlasAllocator$Slot;")
	)
	private DynamicAtlasAllocator.Slot ephemera$keepAnimatedSlots(
		DynamicAtlasAllocator<Object> allocator, Object key, boolean animated,
		Operation<DynamicAtlasAllocator.Slot> original,
		@Local(argsOnly = true) TrackingItemStackRenderState state
	) {
		int plan = GuiItemBakingManager.plan(animated, state);
		boolean discard = GuiItemBakingManager.discardAfterFrame(plan, animated);
		DynamicAtlasAllocator.Slot slot = null;
		// the same state is drawn every frame of a tick: its key remembers the slot, so a still-valid slot
		// needs neither the key hash nor the map probe
		ModelIdentityKey memo = key instanceof ModelIdentityKey identity ? identity : null;
		if (memo != null && allocator instanceof GuiSlotLookup lookup
			&& memo.memoFor(allocator) instanceof DynamicAtlasAllocator.Slot remembered) {
			slot = lookup.ephemera$revalidate(remembered, key, discard);
		}
		if (slot == null) {
			slot = original.call(allocator, key, discard);
			if (memo != null && slot != null) {
				memo.remember(allocator, slot);
			}
		}
		GuiItemBakingManager.afterLookup(plan, slot);
		this.ephemera$lastSlot = slot;
		return slot;
	}

	/** Returns the slot's cached view instead of a new record on every HUD item draw (JFR: ~80 MB / 10 s). */
	@Redirect(
		method = "getOrUpdate",
		at = @At(value = "NEW", target = "net/minecraft/client/gui/render/GuiItemAtlas$SlotView"),
		require = 1
	)
	private GuiItemAtlas.SlotView ephemera$reuseSlotView(
		@Coerce Object textureView, float u0, float v0, float u1, float v1
	) {
		DynamicAtlasAllocator.Slot slot = this.ephemera$lastSlot;
		this.ephemera$lastSlot = null;
		if (slot == null) {
			return ephemera$newSlotView(textureView, u0, v0, u1, v1);
		}
		int perRow = this.slotTextureSize > 0 ? this.textureSize / this.slotTextureSize : 0;
		int index = slot.y() * perRow + slot.x();
		GuiItemAtlas.SlotView[] views = ephemera$slotViews;
		if (views == null && perRow > 0) {
			views = ephemera$slotViews = new GuiItemAtlas.SlotView[perRow * perRow];
		}
		if (views == null || slot.x() >= perRow || index < 0 || index >= views.length) {
			return ephemera$newSlotView(textureView, u0, v0, u1, v1);
		}
		GuiItemAtlas.SlotView cached = views[index];
		if (cached != null && cached.textureView() == textureView
			&& cached.u0() == u0 && cached.v0() == v0 && cached.u1() == u1 && cached.v1() == v1) {
			return cached;
		}
		cached = ephemera$newSlotView(textureView, u0, v0, u1, v1);
		views[index] = cached;
		return cached;
	}

	@Unique
	private static GuiItemAtlas.SlotView ephemera$newSlotView(Object textureView, float u0, float v0, float u1, float v1) {
		try {
			return (GuiItemAtlas.SlotView) EPHEMERA$NEW_SLOT_VIEW.invokeExact(textureView, u0, v0, u1, v1);
		} catch (RuntimeException | Error e) {
			throw e;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$dropSlotViews(CallbackInfo ci) {
		this.ephemera$lastSlot = null;
		GuiItemAtlas.SlotView[] views = ephemera$slotViews;
		if (views != null) {
			Arrays.fill(views, null);
			ephemera$slotViews = null;
		}
	}

	@ModifyReturnValue(method = "getOrUpdate", at = @At("RETURN"))
	private GuiItemAtlas.SlotView ephemera$recordSlotForRetainedGui(GuiItemAtlas.SlotView slotView) {
		GuiRetainedFrameCache.onAtlasSlotLookup(slotView);
		return slotView;
	}
}
