package com.ephemera.mixin.client.gui;

import com.ephemera.core.gui.TextDecorationRunMerger;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.PreparedTextCacheable;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
import net.minecraft.client.gui.font.glyphs.EffectGlyph;
import net.minecraft.network.chat.Style;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.util.ArrayList;
import java.util.List;

/**
 * Vanilla emits one underline/strikethrough quad per glyph. Contiguous quads with identical attributes are
 * collapsed into one quad that replaces the previous one in the effect list. Also pre-sizes the glyph
 * list to 32 entries to avoid repeated {@code ArrayList.grow} reallocations on normal HUD/chat lines.
 */
@Mixin(targets = "net.minecraft.client.gui.Font$PreparedTextBuilder")
abstract class FontPreparedTextBuilderMixin implements PreparedTextCacheable {
	private static final String ACCEPT = "accept(ILnet/minecraft/network/chat/Style;Lnet/minecraft/client/gui/font/glyphs/BakedGlyph;)Z";
	private static final String CREATE_EFFECT = "Lnet/minecraft/client/gui/font/glyphs/EffectGlyph;createEffect(FFFFFIIF)Lnet/minecraft/client/gui/font/TextRenderable;";

	@Shadow private List<TextRenderable> effects;

	// created on the first decorated glyph: most text lines (HUD lines, tooltips) have no decoration at all
	@Unique private TextDecorationRunMerger ephemera$strikethrough;
	@Unique private TextDecorationRunMerger ephemera$underline;
	@Unique private TextRenderable ephemera$lastStrikethrough;
	@Unique private TextRenderable ephemera$lastUnderline;
	@Unique private boolean ephemera$hasObfuscated;
	@Unique private EffectGlyph ephemera$bgGlyph;
	@Unique private TextRenderable ephemera$bgEffect;
	@Unique private float ephemera$bgMinX;
	@Unique private float ephemera$bgMinY;
	@Unique private float ephemera$bgMaxX;
	@Unique private float ephemera$bgMaxY;
	@Unique private int ephemera$bgColor;
	@Unique private static volatile int ephemera$bakedSheetClean = -1;

	@Unique
	private static boolean ephemera$canCacheEffect(EffectGlyph glyph) {
		if (glyph == null || glyph.getClass() != BakedSheetGlyph.class) {
			return false;
		}
		int clean = ephemera$bakedSheetClean;
		if (clean < 0) {
			clean = ClientMixinIntrospection.hasForeignMethodHooks(BakedSheetGlyph.class) ? 0 : 1;
			ephemera$bakedSheetClean = clean;
		}
		return clean == 1;
	}

	// Pass-through @ModifyVariable instead of @Inject: runs on every glyph, and an @Inject on this
	// boolean method allocated a CallbackInfoReturnable per glyph. Descriptor is identical in 26.2 and 26.3.
	@ModifyVariable(method = ACCEPT, at = @At("HEAD"), argsOnly = true)
	private Style ephemera$trackObfuscated(Style style) {
		if (style.isObfuscated()) {
			ephemera$hasObfuscated = true;
		}
		return style;
	}

	@Override
	public boolean ephemera$isCacheable() {
		return !ephemera$hasObfuscated;
	}

	@WrapOperation(
		method = "<init>(Lnet/minecraft/client/gui/Font;FFIIZZ)V",
		at = @At(value = "NEW", target = "()Ljava/util/ArrayList;")
	)
	private ArrayList<?> ephemera$presizeGlyphList(Operation<ArrayList<?>> original) {
		return new ArrayList<>(32);
	}

	@WrapOperation(
		method = "visit(Lnet/minecraft/client/gui/Font$GlyphVisitor;)V",
		at = @At(value = "INVOKE", target = CREATE_EFFECT)
	)
	private TextRenderable ephemera$cacheBackgroundEffect(
		EffectGlyph glyph, float minX, float minY, float maxX, float maxY, float depth,
		int color, int shadowColor, float shadowOffset, Operation<TextRenderable> original
	) {
		if (depth == -0.01f && shadowColor == 0 && shadowOffset == 0.0f && ephemera$canCacheEffect(glyph)) {
			TextRenderable cached = ephemera$bgEffect;
			if (cached != null && ephemera$bgGlyph == glyph
					&& ephemera$bgMinX == minX && ephemera$bgMinY == minY
					&& ephemera$bgMaxX == maxX && ephemera$bgMaxY == maxY
					&& ephemera$bgColor == color) {
				return cached;
			}
			TextRenderable created = original.call(glyph, minX, minY, maxX, maxY, depth, color, shadowColor, shadowOffset);
			if (created instanceof Record) {
				ephemera$bgGlyph = glyph;
				ephemera$bgEffect = created;
				ephemera$bgMinX = minX;
				ephemera$bgMinY = minY;
				ephemera$bgMaxX = maxX;
				ephemera$bgMaxY = maxY;
				ephemera$bgColor = color;
			}
			return created;
		}
		return original.call(glyph, minX, minY, maxX, maxY, depth, color, shadowColor, shadowOffset);
	}

	@WrapOperation(method = ACCEPT, at = @At(value = "INVOKE", target = CREATE_EFFECT, ordinal = 0))
	private TextRenderable ephemera$mergeStrikethrough(
		EffectGlyph glyph, float minX, float minY, float maxX, float maxY, float depth,
		int color, int shadowColor, float shadowOffset, Operation<TextRenderable> original
	) {
		if (!GuiFeatures.get().mergeTextDecorations) {
			return original.call(glyph, minX, minY, maxX, maxY, depth, color, shadowColor, shadowOffset);
		}
		TextDecorationRunMerger merger = ephemera$strikethrough;
		if (merger == null) {
			merger = ephemera$strikethrough = new TextDecorationRunMerger();
		}
		TextRenderable effect = ephemera$decorate(merger, ephemera$lastStrikethrough, glyph,
			minX, minY, maxX, maxY, depth, color, shadowColor, shadowOffset, original);
		ephemera$lastStrikethrough = effect;
		return effect;
	}

	@WrapOperation(method = ACCEPT, at = @At(value = "INVOKE", target = CREATE_EFFECT, ordinal = 1))
	private TextRenderable ephemera$mergeUnderline(
		EffectGlyph glyph, float minX, float minY, float maxX, float maxY, float depth,
		int color, int shadowColor, float shadowOffset, Operation<TextRenderable> original
	) {
		if (!GuiFeatures.get().mergeTextDecorations) {
			return original.call(glyph, minX, minY, maxX, maxY, depth, color, shadowColor, shadowOffset);
		}
		TextDecorationRunMerger merger = ephemera$underline;
		if (merger == null) {
			merger = ephemera$underline = new TextDecorationRunMerger();
		}
		TextRenderable effect = ephemera$decorate(merger, ephemera$lastUnderline, glyph,
			minX, minY, maxX, maxY, depth, color, shadowColor, shadowOffset, original);
		ephemera$lastUnderline = effect;
		return effect;
	}

	@Unique
	private TextRenderable ephemera$decorate(
		TextDecorationRunMerger merger, TextRenderable previous, EffectGlyph glyph,
		float minX, float minY, float maxX, float maxY, float depth,
		int color, int shadowColor, float shadowOffset, Operation<TextRenderable> original
	) {
		if (merger.extendOrStart(minX, minY, maxX, maxY, depth, color, shadowColor, shadowOffset)) {
			int index = ephemera$indexOfIdentity(previous);
			if (index >= 0) {
				effects.remove(index);
				TextRenderable merged = original.call(glyph, merger.minX(), merger.minY(), merger.maxX(), merger.maxY(),
					merger.depth(), merger.color(), merger.shadowColor(), merger.shadowOffset());
				if (merged == null) {
					// An inner wrap (e.g. Aurora's FontDecorationMergeMixin) deferred this span.
					merger.reset();
				}
				return merged;
			}
			// previous quad is gone (effects discarded): restart the run from this quad alone
			merger.reset();
			merger.extendOrStart(minX, minY, maxX, maxY, depth, color, shadowColor, shadowOffset);
		}
		TextRenderable result = original.call(glyph, minX, minY, maxX, maxY, depth, color, shadowColor, shadowOffset);
		if (result == null) {
			merger.reset();
		}
		return result;
	}

	@Unique
	private int ephemera$indexOfIdentity(TextRenderable target) {
		List<TextRenderable> list = effects;
		if (list == null || target == null) {
			return -1;
		}
		for (int i = list.size() - 1; i >= 0; i--) {
			if (list.get(i) == target) {
				return i;
			}
		}
		return -1;
	}
}
