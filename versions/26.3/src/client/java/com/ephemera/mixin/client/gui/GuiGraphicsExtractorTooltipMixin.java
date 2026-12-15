package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiTooltipCache;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipPositioner;
import net.minecraft.client.gui.screens.inventory.tooltip.DefaultTooltipPositioner;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.tooltip.TooltipComponent;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * MC 26.3 7-argument {@code setTooltipForNextFrame} overload: avoids per-frame {@code Stream} and
 * {@code ClientTextTooltip} churn when hovering items inside inventories, chests, and PvP menus.
 */
@Mixin(GuiGraphicsExtractor.class)
abstract class GuiGraphicsExtractorTooltipMixin {
	@Shadow
	private void setTooltipForNextFrameInternal(
		Font font,
		List<ClientTooltipComponent> components,
		int x,
		int y,
		ClientTooltipPositioner positioner,
		@Nullable Identifier style,
		boolean focused,
		boolean showBackground
	) {
		throw new AssertionError();
	}

	/**
	 * @author Ephemera
	 * @reason Replaces Java {@code Stream}/{@code ReferencePipeline} + {@code Optional.ifPresent}
	 *         allocations with {@link GuiTooltipCache#convertComponents}.
	 */
	@Overwrite
	public void setTooltipForNextFrame(
		Font font,
		List<Component> lines,
		Optional<TooltipComponent> image,
		int x,
		int y,
		@Nullable Identifier style,
		boolean showBackground
	) {
		this.setTooltipForNextFrameInternal(
			font, GuiTooltipCache.convertComponents(lines, image), x, y, DefaultTooltipPositioner.INSTANCE, style, false, showBackground
		);
	}
}
