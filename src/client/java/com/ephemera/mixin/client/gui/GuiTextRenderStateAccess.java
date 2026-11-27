package com.ephemera.mixin.client.gui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.util.FormattedCharSequence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(GuiTextRenderState.class)
public interface GuiTextRenderStateAccess {
	@Accessor("font") Font ephemera$font();
	@Accessor("text") FormattedCharSequence ephemera$text();
	@Accessor("x") int ephemera$x();
	@Accessor("y") int ephemera$y();
	@Accessor("color") int ephemera$color();
	@Accessor("backgroundColor") int ephemera$backgroundColor();
	@Accessor("dropShadow") boolean ephemera$dropShadow();
	@Accessor("includeEmpty") boolean ephemera$includeEmpty();
	@Accessor("preparedText") Font.PreparedText ephemera$preparedText();
}
