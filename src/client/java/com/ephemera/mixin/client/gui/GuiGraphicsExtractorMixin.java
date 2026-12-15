package com.ephemera.mixin.client.gui;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.gui.GuiBlitCache;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiFillCache;
import com.ephemera.render.gui.GuiItemStateCache;
import com.ephemera.render.gui.GuiItemStateReuseAccess;
import com.ephemera.render.gui.GuiSharedPoseStack;
import com.ephemera.render.gui.GuiTooltipCache;
import com.ephemera.render.item.TickInvariantItemModel;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.List;
import java.util.Optional;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import net.minecraft.ReportedException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipPositioner;
import net.minecraft.client.gui.screens.inventory.tooltip.DefaultTooltipPositioner;
import net.minecraft.client.renderer.item.TrackingItemStackRenderState;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.state.gui.TiledBlitRenderState;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.inventory.tooltip.TooltipComponent;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fc;
import org.joml.Matrix3x2fStack;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(GuiGraphicsExtractor.class)
abstract class GuiGraphicsExtractorMixin {
	@Unique private static final GuiFillCache EPHEMERA$FILLS = new GuiFillCache();
	@Unique private static final Matrix3x2f EPHEMERA$IDENTITY_POSE = new Matrix3x2f();
	// Two immutable snapshots per set. Integer HUD translations share many low float bits.
	@Unique private static final int EPHEMERA$POSE_SET_BITS = 6;
	@Unique private static final Matrix3x2f[] EPHEMERA$POSE_CACHE = new Matrix3x2f[2 << EPHEMERA$POSE_SET_BITS];
	@Unique private static final String[] EPHEMERA$COUNT_STRINGS = ephemera$initCountStrings();

	@Unique
	private static String[] ephemera$initCountStrings() {
		String[] arr = new String[100];
		for (int i = 0; i < arr.length; i++) {
			arr[i] = Integer.toString(i);
		}
		return arr;
	}

	@Shadow @Final private Minecraft minecraft;
	@Shadow @Final private Matrix3x2fStack pose;
	@Shadow @Final public GuiGraphicsExtractor.ScissorStack scissorStack;
	@Shadow @Final public GuiRenderState guiRenderState;

	@Shadow
	private void setTooltipForNextFrameInternal(
		Font font,
		List<ClientTooltipComponent> components,
		int x,
		int y,
		ClientTooltipPositioner positioner,
		@Nullable Identifier style,
		boolean focused
	) {
		throw new AssertionError();
	}

	@Unique private Matrix3x2f ephemera$lastPoseSnapshot;

	// Gui.extractRenderState constructs vanilla's single outer GuiGraphicsExtractor per frame
	// and discards it after applyCursor. Lending is scoped via GuiSharedPoseStack so any nested
	// or out-of-band extractor constructed by a third-party mod always receives a private stack.
	@Unique private static volatile Thread ephemera$renderThread;
	@Unique private static int ephemera$stackGate = -1; // -1 = unknown, 1 = allowed, 0 = foreign mixins

	@Unique
	private static boolean ephemera$isRenderThread() {
		Thread cur = Thread.currentThread();
		if (cur == ephemera$renderThread) {
			return true;
		}
		if (ephemera$renderThread == null && RenderSystem.isOnRenderThread()) {
			ephemera$renderThread = cur;
			return true;
		}
		return false;
	}

	@Unique
	private static boolean ephemera$stackAllowed() {
		if (!ephemera$isRenderThread()) {
			return false;
		}
		int gate = ephemera$stackGate;
		if (gate < 0) {
			gate = ClientMixinIntrospection.hasForeignMixins(GuiGraphicsExtractor.class) ? 0 : 1;
			ephemera$stackGate = gate;
		}
		return gate == 1;
	}

	/**
	 * Returns a reusable {@link Matrix3x2fStack} for {@code new Matrix3x2fStack(16)} during
	 * vanilla's outer {@code Gui.extractRenderState} call, eliminating its eager
	 * {@code Matrix3x2f[15]} + 15-entry churn on every frame while giving nested or third-party
	 * extractors fresh private stacks.
	 */
	@Redirect(
		method = "<init>(Lnet/minecraft/client/Minecraft;Lnet/minecraft/client/renderer/state/gui/GuiRenderState;II)V",
		at = @At(value = "NEW", target = "(I)Lorg/joml/Matrix3x2fStack;"),
		require = 1
	)
	private static Matrix3x2fStack ephemera$reuseMatrixStack(int stackSize) {
		return GuiSharedPoseStack.acquire(stackSize, ephemera$stackAllowed());
	}

	/**
	 * Returns an immutable {@link Matrix3x2f} snapshot matching {@code src}, sharing a single
	 * identity instance, reusing the last snapshot, and consulting a render-thread cache
	 * for repeating container/HUD translations (exact raw float bit equality).
	 */
	@Unique
	private Matrix3x2f ephemera$snapshotPose(Matrix3x2fc src) {
		float m00 = src.m00();
		float m01 = src.m01();
		float m10 = src.m10();
		float m11 = src.m11();
		float m20 = src.m20();
		float m21 = src.m21();
		if (m00 == 1.0f && m11 == 1.0f && m01 == 0.0f && m10 == 0.0f && m20 == 0.0f && m21 == 0.0f) {
			return EPHEMERA$IDENTITY_POSE;
		}
		int b00 = Float.floatToRawIntBits(m00);
		int b01 = Float.floatToRawIntBits(m01);
		int b10 = Float.floatToRawIntBits(m10);
		int b11 = Float.floatToRawIntBits(m11);
		int b20 = Float.floatToRawIntBits(m20);
		int b21 = Float.floatToRawIntBits(m21);
		Matrix3x2f last = ephemera$lastPoseSnapshot;
		if (last != null
			&& Float.floatToRawIntBits(last.m00) == b00 && Float.floatToRawIntBits(last.m01) == b01
			&& Float.floatToRawIntBits(last.m10) == b10 && Float.floatToRawIntBits(last.m11) == b11
			&& Float.floatToRawIntBits(last.m20) == b20 && Float.floatToRawIntBits(last.m21) == b21) {
			return last;
		}
		if (ephemera$isRenderThread()) {
			int h = b20 * 0x9E3779B9 ^ b21 * 0x85EBCA6B ^ b00 * 31 ^ b11 * 17 ^ b01 ^ b10;
			int slot = ((h ^ (h >>> 16)) * 0x9E3779B9) >>> (32 - EPHEMERA$POSE_SET_BITS) << 1;
			for (int i = slot; i <= slot + 1; i++) {
				Matrix3x2f cached = EPHEMERA$POSE_CACHE[i];
				if (cached != null
					&& Float.floatToRawIntBits(cached.m00) == b00 && Float.floatToRawIntBits(cached.m01) == b01
					&& Float.floatToRawIntBits(cached.m10) == b10 && Float.floatToRawIntBits(cached.m11) == b11
					&& Float.floatToRawIntBits(cached.m20) == b20 && Float.floatToRawIntBits(cached.m21) == b21) {
					ephemera$lastPoseSnapshot = cached;
					return cached;
				}
			}
			Matrix3x2f copy = new Matrix3x2f(m00, m01, m10, m11, m20, m21);
			EPHEMERA$POSE_CACHE[slot + 1] = EPHEMERA$POSE_CACHE[slot];
			EPHEMERA$POSE_CACHE[slot] = copy;
			ephemera$lastPoseSnapshot = copy;
			return copy;
		}
		Matrix3x2f copy = new Matrix3x2f(m00, m01, m10, m11, m20, m21);
		ephemera$lastPoseSnapshot = copy;
		return copy;
	}

	// Bare method names select only the first overload. The texture-view overload
	// takes version-specific GPU types, so search both innerBlit methods for NEW.
	@Redirect(
		method = {"innerFill", "innerBlit*", "innerTiledBlit",
			"text(Lnet/minecraft/client/gui/Font;Lnet/minecraft/util/FormattedCharSequence;IIIZ)V",
			"map", "createDefaultTextParameters"},
		at = @At(value = "NEW", target = "(Lorg/joml/Matrix3x2fc;)Lorg/joml/Matrix3x2f;"),
		expect = 6,
		require = 0
	)
	private Matrix3x2f ephemera$reusePoseSnapshot(Matrix3x2fc src) {
		return ephemera$snapshotPose(src);
	}

	@Redirect(method = "innerFill",
		at = @At(value = "NEW", target = "net/minecraft/client/renderer/state/gui/ColoredRectangleRenderState"),
		require = 0)
	private ColoredRectangleRenderState ephemera$reuseFill(@Coerce Object pipeline, TextureSetup texture,
			Matrix3x2fc pose, int x0, int y0, int x1, int y1, int top, int bottom, ScreenRectangle clip) {
		return GuiFillCache.create(ephemera$isRenderThread() ? EPHEMERA$FILLS : null,
			pipeline, texture, pose, x0, y0, x1, y1, top, bottom, clip);
	}

	@Redirect(method = "innerBlit*",
		at = @At(value = "NEW", target = "net/minecraft/client/renderer/state/gui/BlitRenderState"),
		require = 0)
	private BlitRenderState ephemera$reuseBlit(@Coerce Object pipeline, TextureSetup texture,
			Matrix3x2f pose, int x0, int y0, int x1, int y1, float u0, float u1, float v0, float v1,
			int color, ScreenRectangle clip) {
		return GuiBlitCache.createBlit(ephemera$isRenderThread() ? GuiBlitCache.renderThreadInstance() : null,
			pipeline, texture, pose, x0, y0, x1, y1, u0, u1, v0, v1, color, clip);
	}

	@Redirect(method = "innerTiledBlit",
		at = @At(value = "NEW", target = "net/minecraft/client/renderer/state/gui/TiledBlitRenderState"),
		require = 0)
	private TiledBlitRenderState ephemera$reuseTiledBlit(@Coerce Object pipeline, TextureSetup texture,
			Matrix3x2f pose, int tileWidth, int tileHeight, int x0, int y0, int x1, int y1,
			float u0, float u1, float v0, float v1, int color, ScreenRectangle clip) {
		return GuiBlitCache.createTiledBlit(ephemera$isRenderThread() ? GuiBlitCache.renderThreadInstance() : null,
			pipeline, texture, pose, tileWidth, tileHeight, x0, y0, x1, y1, u0, u1, v0, v1, color, clip);
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates per-slot {@code CallbackInfo} and {@code @WrapOperation} allocations
	 *         (~15 MB / 6s in inventory/HUD scenes) while preserving exact vanilla item resolution,
	 *         {@link GuiItemStateCache} reuse, {@link GuiItemRenderState} wrapper reuse, and
	 *         {@link ReportedException} crash details.
	 */
	@Overwrite
	private void item(LivingEntity owner, Level level, ItemStack stack, int x, int y, int seed) {
		if (stack.isEmpty()) {
			return;
		}
		boolean cacheEnabled = GuiFeatures.get().itemStateCache;
		try {
			TrackingItemStackRenderState state = cacheEnabled
				? GuiItemStateCache.find(stack, level, owner, seed)
				: null;
			boolean cachedHit = state != null;
			if (state == null) {
				state = new TrackingItemStackRenderState();
				this.minecraft.getItemModelResolver().updateForTopItem(state, stack, ItemDisplayContext.GUI, level, owner, seed);
				if (cacheEnabled) {
					Identifier modelId = stack.get(DataComponents.ITEM_MODEL);
					boolean tickInvariant = modelId != null
						&& this.minecraft.getModelManager().getItemModel(modelId) instanceof TickInvariantItemModel ti
						&& ti.ephemera$isTickInvariant();
					GuiItemStateCache.store(stack, level, owner, seed, state, tickInvariant);
				}
			}
			Matrix3x2f poseSnap = ephemera$snapshotPose(this.pose);
			ScreenRectangle scissor = this.scissorStack.peek();
			GuiItemRenderState itemRenderState = null;
			GuiItemStateReuseAccess reuse = cacheEnabled && (Object) state instanceof GuiItemStateReuseAccess acc ? acc : null;
			if (cachedHit && reuse != null) {
				GuiItemRenderState prev = reuse.ephemera$cachedGuiItemState();
				if (prev != null && prev.pose() == poseSnap && prev.x() == x && prev.y() == y
						&& prev.scissorArea() == scissor) {
					itemRenderState = prev;
				}
			}
			if (itemRenderState == null) {
				itemRenderState = new GuiItemRenderState(poseSnap, state, x, y, scissor);
				if (reuse != null && !state.isOversizedInGui()) {
					reuse.ephemera$setCachedGuiItemState(itemRenderState);
				}
			}
			this.guiRenderState.addItem(itemRenderState);
		} catch (Throwable t) {
			CrashReport report = CrashReport.forThrowable(t, "Rendering item");
			CrashReportCategory category = report.addCategory("Item being rendered");
			category.setDetail("Item Type", () -> String.valueOf(stack.getItem()));
			category.setDetail("Item Components", () -> String.valueOf(stack.getComponents()));
			category.setDetail("Item Foil", () -> String.valueOf(stack.hasFoil()));
			throw new ReportedException(report);
		}
	}

	@Redirect(
		method = "itemCount",
		at = @At(value = "INVOKE", target = "Ljava/lang/String;valueOf(I)Ljava/lang/String;")
	)
	private static String ephemera$cachedItemCountString(int count) {
		return count >= 0 && count < EPHEMERA$COUNT_STRINGS.length
			? EPHEMERA$COUNT_STRINGS[count]
			: Integer.toString(count);
	}

	/**
	 * @author Ephemera
	 * @reason Replaces Java {@code Stream}/{@code ReferencePipeline} allocations with a direct loop.
	 */
	@Overwrite
	public void setTooltipForNextFrame(
		Font font,
		List<FormattedCharSequence> lines,
		Optional<TooltipComponent> image,
		ClientTooltipPositioner positioner,
		int x,
		int y,
		boolean focused,
		@Nullable Identifier style
	) {
		this.setTooltipForNextFrameInternal(
			font, GuiTooltipCache.convertSequences(lines, image), x, y, positioner, style, focused
		);
	}

	/**
	 * @author Ephemera
	 * @reason Replaces Java {@code Stream}/{@code ReferencePipeline} allocations with a direct cached lookup.
	 */
	@Overwrite
	public void setComponentTooltipForNextFrame(
		Font font,
		List<Component> lines,
		int x,
		int y,
		@Nullable Identifier style
	) {
		this.setTooltipForNextFrameInternal(
			font, GuiTooltipCache.convertComponents(lines, Optional.empty()), x, y, DefaultTooltipPositioner.INSTANCE, style, false
		);
	}

	/**
	 * @author Ephemera
	 * @reason Replaces Java {@code Stream}/{@code ReferencePipeline} allocations with a direct loop.
	 */
	@Overwrite
	public void setTooltipForNextFrame(
		Font font,
		List<? extends FormattedCharSequence> lines,
		int x,
		int y,
		@Nullable Identifier style
	) {
		this.setTooltipForNextFrameInternal(
			font, GuiTooltipCache.convertSequences(lines, null), x, y, DefaultTooltipPositioner.INSTANCE, style, false
		);
	}

	/**
	 * @author Ephemera
	 * @reason Replaces Java {@code Stream}/{@code ReferencePipeline} allocations with a direct loop.
	 */
	@Overwrite
	public void setTooltipForNextFrame(
		Font font,
		List<FormattedCharSequence> lines,
		ClientTooltipPositioner positioner,
		int x,
		int y,
		boolean focused
	) {
		this.setTooltipForNextFrameInternal(
			font, GuiTooltipCache.convertSequences(lines, null), x, y, positioner, null, focused
		);
	}
}
