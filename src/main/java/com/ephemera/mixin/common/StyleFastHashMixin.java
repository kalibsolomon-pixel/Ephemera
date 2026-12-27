package com.ephemera.mixin.common;

import java.util.Objects;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Eliminates the per-call {@code new Object[10]} varargs array allocated by vanilla's
 * {@code Objects.hash(...)} inside {@link Style#hashCode()} (~1.2–1.7 MB / 6 s in GUI text
 * caches) and caches the hash on this immutable value object with bit-exact vanilla parity.
 */
@Mixin(Style.class)
abstract class StyleFastHashMixin {
	@Shadow @Final @Nullable TextColor color;
	@Shadow @Final @Nullable Integer shadowColor;
	@Shadow @Final @Nullable Boolean bold;
	@Shadow @Final @Nullable Boolean italic;
	@Shadow @Final @Nullable Boolean underlined;
	@Shadow @Final @Nullable Boolean strikethrough;
	@Shadow @Final @Nullable Boolean obfuscated;
	@Shadow @Final @Nullable ClickEvent clickEvent;
	@Shadow @Final @Nullable HoverEvent hoverEvent;
	@Shadow @Final @Nullable String insertion;

	// Single-int benign-race cache (String.hashCode pattern): another thread can never observe a
	// "computed=true" flag ahead of a zero cachedHash. True zero hashes recompute without allocation.
	@Unique private int ephemera$cachedHash;

	/**
	 * @author Ephemera
	 * @reason Computes the exact {@code Arrays.hashCode(new Object[]{...})} value of vanilla's
	 *         {@code Objects.hash(...)} without allocating an {@code Object[10]} per call.
	 */
	@Overwrite
	public int hashCode() {
		// HoverEvent.ShowText can wrap a MutableComponent and ClickEvent.Custom can hold mutable NBT,
		// so only cache styles without hover or click events.
		boolean cacheable = this.hoverEvent == null && this.clickEvent == null;
		int h = cacheable ? this.ephemera$cachedHash : 0;
		if (h != 0) {
			return h;
		}
		h = 1;
		h = 31 * h + Objects.hashCode(this.color);
		h = 31 * h + Objects.hashCode(this.shadowColor);
		h = 31 * h + Objects.hashCode(this.bold);
		h = 31 * h + Objects.hashCode(this.italic);
		h = 31 * h + Objects.hashCode(this.underlined);
		h = 31 * h + Objects.hashCode(this.strikethrough);
		h = 31 * h + Objects.hashCode(this.obfuscated);
		h = 31 * h + Objects.hashCode(this.clickEvent);
		h = 31 * h + Objects.hashCode(this.hoverEvent);
		h = 31 * h + Objects.hashCode(this.insertion);
		if (cacheable && h != 0) {
			this.ephemera$cachedHash = h;
		}
		return h;
	}
}
