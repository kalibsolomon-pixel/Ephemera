package com.ephemera.mixin.client.gui;

import java.util.List;
import java.util.Optional;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.server.packs.metadata.MetadataSectionType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Eliminates the per-call {@code ImmutableCollections$ListItr} allocation in
 * {@code SpriteContents.getAdditionalMetadata}, which is invoked on every
 * {@code GuiGraphicsExtractor.blitSprite()} -> {@code getSpriteScaling()} lookup.
 */
@Mixin(SpriteContents.class)
abstract class SpriteContentsMetadataFastMixin {
	@Shadow @Final private List<MetadataSectionType.WithValue<?>> additionalMetadata;

	/**
	 * @author Ephemera
	 * @reason Indexed scan avoids per-call List.iterator() allocation on hot GUI sprite blits.
	 */
	@Overwrite
	public <T> Optional<T> getAdditionalMetadata(MetadataSectionType<T> type) {
		List<MetadataSectionType.WithValue<?>> list = this.additionalMetadata;
		int size = list.size();
		for (int i = 0; i < size; i++) {
			Optional<T> unwrapped = list.get(i).unwrapToType(type);
			if (unwrapped.isPresent()) {
				return unwrapped;
			}
		}
		return Optional.empty();
	}
}
