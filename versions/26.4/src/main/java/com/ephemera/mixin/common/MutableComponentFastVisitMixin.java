package com.ephemera.mixin.common;

import java.util.List;
import java.util.Optional;
import java.util.RandomAccess;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentContents;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Overrides {@link Component#visitUnbounded} on {@link MutableComponent} with an indexed sibling scan
 * (and direct field access), eliminating per-visit {@code ArrayList$Itr} and
 * {@code ImmutableCollections$ListItr} allocations during HUD/scoreboard/nametag text traversal.
 */
@Mixin(MutableComponent.class)
abstract class MutableComponentFastVisitMixin implements Component {
	@Shadow @Final private ComponentContents contents;
	@Shadow @Final private List<Component> siblings;
	@Shadow private Style style;

	@Override
	public <T> Optional<T> visitUnbounded(FormattedText.StyledContentConsumer<T> consumer, Style parentStyle) {
		Style resolved = this.style.applyTo(parentStyle);
		Optional<T> own = this.contents.visitUnbounded(consumer, resolved);
		if (own.isPresent()) {
			return own;
		}
		List<Component> sibs = this.siblings;
		int count = sibs.size();
		if (count == 0) {
			return Optional.empty();
		}
		if (sibs instanceof RandomAccess) {
			for (int i = 0; i < count; i++) {
				Optional<T> child = sibs.get(i).visitUnbounded(consumer, resolved);
				if (child.isPresent()) {
					return child;
				}
			}
		} else {
			for (Component sibling : sibs) {
				Optional<T> child = sibling.visitUnbounded(consumer, resolved);
				if (child.isPresent()) {
					return child;
				}
			}
		}
		return Optional.empty();
	}

	@Override
	public <T> Optional<T> visitUnbounded(FormattedText.ContentConsumer<T> consumer) {
		Optional<T> own = this.contents.visitUnbounded(consumer);
		if (own.isPresent()) {
			return own;
		}
		List<Component> sibs = this.siblings;
		int count = sibs.size();
		if (count == 0) {
			return Optional.empty();
		}
		if (sibs instanceof RandomAccess) {
			for (int i = 0; i < count; i++) {
				Optional<T> child = sibs.get(i).visitUnbounded(consumer);
				if (child.isPresent()) {
					return child;
				}
			}
		} else {
			for (Component sibling : sibs) {
				Optional<T> child = sibling.visitUnbounded(consumer);
				if (child.isPresent()) {
					return child;
				}
			}
		}
		return Optional.empty();
	}
}
