package com.ephemera.mixin.client.gui;

import com.ephemera.core.gui.AtlasRow;
import com.ephemera.core.gui.ModelIdentityKey;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.render.gui.GuiAtlasSlotState;
import com.ephemera.render.gui.GuiItemBakingManager;
import com.ephemera.render.gui.GuiItemBatchAccess;
import com.ephemera.render.gui.GuiItemLayer;
import com.ephemera.render.gui.GuiRetainedFrameCache;
import com.ephemera.render.gui.GuiSlotLookup;
import com.ephemera.visuals.VisualsRuntime;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.PoseStack;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import net.minecraft.client.gui.render.DynamicAtlasAllocator;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.item.TrackingItemStackRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GuiItemAtlas.class)
abstract class GuiItemAtlasMixin implements GuiItemBatchAccess {
	// SlotView's texture-view type moved packages in 26.3, so misses construct through a handle
	// typed with Object (as the cache compares it by identity only).
	@Unique private static final MethodHandle EPHEMERA$NEW_SLOT_VIEW = ephemera$resolveSlotViewConstructor();

	@Shadow @Final private int textureSize;
	@Shadow @Final private int slotTextureSize;
	@Shadow @Final private GpuTextureView textureView;
	@Shadow @Final private GpuTextureView depthTextureView;

	// One SlotView per allocator slot, indexed y * slotsPerRow + x. A slot's coordinates are final
	// and so are the atlas texture view and sizes, so a slot's view never changes while the atlas
	// lives; the identity and UV checks on every hit only guard against that ever changing.
	@Unique private GuiItemAtlas.SlotView[] ephemera$slotViews;
	@Unique private DynamicAtlasAllocator.Slot ephemera$lastSlot;
	@Unique private TrackingItemStackRenderState ephemera$currentItem;
	@Unique private boolean ephemera$collecting;
	@Unique private boolean ephemera$rowClear;
	@Unique private boolean ephemera$rowUsesBlockLight;
	@Unique private final AtlasRow<ItemStackRenderState> ephemera$row =
		new AtlasRow<>(16, (x, y, row) -> drawToSlot(x, y, ephemera$rowClear, row.item(0)));

	@Shadow private void drawToSlot(int x, int y, boolean clear, ItemStackRenderState state) {
		throw new AssertionError();
	}

	@Override
	public void ephemera$beginItems() {
		ephemera$collecting = true;
	}

	@Override
	public void ephemera$endItems() {
		ephemera$collecting = false;
		ephemera$row.flush();
	}

	@WrapWithCondition(method = "getOrUpdate", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/render/GuiItemAtlas;drawToSlot(IIZLnet/minecraft/client/renderer/item/ItemStackRenderState;)V"))
	private boolean ephemera$drawImmediately(GuiItemAtlas atlas, int x, int y, boolean clear, ItemStackRenderState state) {
		if (!ephemera$collecting) return true;
		if (ephemera$fitsSlot(state)) {
			boolean blockLight = state.usesBlockLight();
			if (!ephemera$row.isEmpty() && (clear != ephemera$rowClear || blockLight != ephemera$rowUsesBlockLight)) {
				ephemera$row.flush();
			}
			ephemera$rowClear = clear;
			ephemera$rowUsesBlockLight = blockLight;
			ephemera$row.add(x, y, state);
			return false;
		}
		ephemera$row.flush();
		return true;
	}

	@Unique
	private static boolean ephemera$fitsSlot(ItemStackRenderState state) {
		if (state.isOversizedInGui() || VisualsRuntime.externalShadersActive()) return false;
		var access = (ItemStackRenderStateAccessor) state;
		int layers = access.ephemera$activeLayerCount();
		if (layers <= 0) return false;
		var layerArray = access.ephemera$layers();
		for (int i = 0; i < layers; i++) {
			if (((GuiItemLayer) layerArray[i]).ephemera$hasSpecialRenderer()) return false;
		}
		var box = state.getModelBoundingBox();
		return AtlasRow.fits(box.minX, box.minY, box.maxX, box.maxY);
	}

	/**
	 * Routes EVERY {@code GuiItemAtlas.drawToSlot} clear on Vulkan (batched rows AND unbatched
	 * special/3D/reclaimed items) through the atlas's existing {@code textureView}/{@code depthTextureView}
	 * with a scoped {@code RenderArea}, avoiding vanilla's per-slot {@code vkCreateImageView} /
	 * {@code vkDestroyImageView} churn and transfer-sync barrier flushes.
	 */
	@ModifyVariable(method = "drawToSlot", at = @At("HEAD"), argsOnly = true, ordinal = 0)
	private boolean ephemera$vulkanFastSlotClear(
		boolean clear,
		@Local(argsOnly = true, ordinal = 0) int x,
		@Local(argsOnly = true, ordinal = 1) int y
	) {
		if (clear && RenderPlatform.clearItemRow(textureView, depthTextureView,
				x * slotTextureSize, textureSize - (y + 1) * slotTextureSize,
				slotTextureSize * ephemera$row.width(), slotTextureSize)) {
			return false;
		}
		return clear;
	}

	// 26.3 adds a trailing argument and moves CommandEncoder. Both versions have
	// one rectangular clear in drawToSlot, with width at argument six.
	@ModifyArg(method = "drawToSlot", at = @At(value = "INVOKE", target = "clearColorAndDepthTextures"),
		index = 6, require = 1, allow = 1)
	private int ephemera$clearRowWidth(int width) {
		return width * ephemera$row.width();
	}

	@ModifyArg(method = "drawToSlot", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/systems/RenderSystem;enableScissorForRenderTypeDraws(IIII)V"), index = 2)
	private int ephemera$clipRowWidth(int width) {
		return width * ephemera$row.width();
	}

	@WrapOperation(method = "drawToSlot", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/item/ItemStackRenderState;submit(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;III)V"))
	private void ephemera$submitRow(ItemStackRenderState first, PoseStack pose, SubmitNodeCollector collector,
			int light, int overlay, int outline, Operation<Void> original) {
		original.call(first, pose, collector, light, overlay, outline);
		// The atlas pose already scales a unit to the slot size and is popped after drawing.
		for (int i = 1; i < ephemera$row.width(); i++) {
			pose.translate(1f, 0f, 0f);
			original.call(ephemera$row.item(i), pose, collector, light, overlay, outline);
		}
	}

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

	// Capture getOrUpdate's argument without @Local on the @Redirect below, avoiding MixinExtras's
	// per-call LocalRefImpl box allocation (8.4% = ~22 MB/5s in gui_pvp_hud).
	@ModifyVariable(method = "getOrUpdate", at = @At("HEAD"), argsOnly = true, ordinal = 0)
	private TrackingItemStackRenderState ephemera$captureCurrentItem(TrackingItemStackRenderState state) {
		this.ephemera$currentItem = state;
		return state;
	}

	@Redirect(
		method = "getOrUpdate",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/DynamicAtlasAllocator;getOrAllocate(Ljava/lang/Object;Z)Lnet/minecraft/client/gui/render/DynamicAtlasAllocator$Slot;")
	)
	private DynamicAtlasAllocator.Slot ephemera$keepAnimatedSlots(
		DynamicAtlasAllocator<Object> allocator, Object key, boolean animated
	) {
		TrackingItemStackRenderState state = this.ephemera$currentItem;
		this.ephemera$currentItem = null;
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
			slot = allocator.getOrAllocate(key, discard);
			if (memo != null && slot != null) {
				memo.remember(allocator, slot);
			}
		}
		GuiItemBakingManager.afterLookup(plan, slot, state);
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
		this.ephemera$currentItem = null;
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
