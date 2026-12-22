package com.ephemera.render.culling;

import java.util.Optional;
import net.minecraft.network.chat.FormattedText;

/** Render-thread scratch. Count across component boundaries without flattening the text. */
final class DisplayTextBounds implements FormattedText.ContentConsumer<Void> {
	private int width, chars, longest, lines;

	double reach(FormattedText text, int lineWidth, float scale) {
		width = Math.max(1, lineWidth);
		chars = longest = lines = 0;
		text.visit(this);
		finishLine();
		double halfWidth = Math.max(0.75, (Math.min(width, Math.max(20, longest * 9)) * 0.0125 + 0.25) * scale);
		double height = Math.max(0.75, (lines * 0.25 + 0.35) * scale);
		return Math.hypot(halfWidth, height);
	}

	@Override
	public Optional<Void> accept(String part) {
		int start = 0;
		for (int end; (end = part.indexOf('\n', start)) >= 0; start = end + 1) {
			chars += end - start;
			finishLine();
		}
		chars += part.length() - start;
		return Optional.empty();
	}

	private void finishLine() {
		lines += 1 + (chars * 9) / width;
		longest = Math.max(longest, chars);
		chars = 0;
	}

	/** Of the text last measured, in blocks. */
	float height(float scale) {
		return lines * .25f * scale;
	}
}
