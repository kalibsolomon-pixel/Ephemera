package com.ephemera.render.gui;

import java.util.function.Consumer;
import net.minecraft.client.gui.ActiveTextCollector;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.ActiveArea;
import net.minecraft.client.gui.font.EmptyArea;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.network.chat.Style;
import org.joml.Matrix3x2f;
import org.joml.Vector2f;

/**
 * Vanilla's {@code ActiveTextCollector.findElementUnderCursor} for a text state whose glyphs were
 * prepared at origin ({@link OriginNormalizedText}).
 *
 * <p>The hit test maps the cursor into the state's local space through its pose and compares it
 * with each glyph's active area. Origin-normalized glyphs sit at {@code (0, 0)} rather than the
 * state's {@code (x, y)}, which {@code GuiTextBatcher} adds only when drawing, so the cursor is
 * moved back by the same offset. Without this, hover tooltips and click events on every
 * normalized line (all chat lines) were never found.
 */
public final class OriginTextHitTest {
	private OriginTextHitTest() {}

	/** @return false when {@code text} is not origin-normalized and vanilla's test applies */
	public static boolean find(GuiTextRenderState text, float testX, float testY, Consumer<Style> output) {
		// Preparing decides normalization; vanilla's bounds() would prepare first too.
		Font.PreparedText prepared = text.ensurePrepared();
		if (!(((Object) text) instanceof OriginNormalizedText norm) || !norm.ephemera$isOriginNormalized()) {
			return false;
		}
		ScreenRectangle bounds = text.bounds();
		if (bounds == null || !bounds.containsPoint((int) testX, (int) testY)) {
			return true;
		}
		Vector2f local = text.pose.invert(new Matrix3x2f()).transformPosition(new Vector2f(testX, testY));
		float localX = local.x - norm.ephemera$offsetX();
		float localY = local.y - norm.ephemera$offsetY();
		prepared.visit(new Font.GlyphVisitor() {
			@Override
			public void acceptGlyph(TextRenderable.Styled glyph) {
				acceptActiveArea(glyph);
			}

			@Override
			public void acceptEmptyArea(EmptyArea empty) {
				acceptActiveArea(empty);
			}

			private void acceptActiveArea(ActiveArea area) {
				if (ActiveTextCollector.isPointInRectangle(localX, localY,
						area.activeLeft(), area.activeTop(), area.activeRight(), area.activeBottom())) {
					output.accept(area.style());
				}
			}
		});
		return true;
	}
}
