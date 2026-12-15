package com.ephemera.render.gui;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.Arrays;
import java.util.Objects;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.StagedVertexBuffer;

/**
 * Per-{@link GuiRenderer} cursor cache for {@link GuiRenderer.Draw} records across frames.
 *
 * <p>Because {@code StagedVertexBuffer} pools {@link StagedVertexBuffer.Draw} handles in
 * deterministic FIFO order across frames, stable HUD/GUI draw sequences hit index-for-index with
 * zero heap allocation. Trailing slots from closed screens are cleared immediately in {@link #end()}
 * and closed texture views are never retained.
 */
public final class GuiDrawCache {
	private final GuiRenderer.Draw[] previous = new GuiRenderer.Draw[128];
	private int size;
	private int cursor = -1;

	public void begin() {
		cursor = 0;
	}

	public void end() {
		int used = Math.max(0, cursor);
		if (used < size) {
			Arrays.fill(previous, used, size, null);
		}
		size = used;
		cursor = -1;
	}

	public void clear() {
		if (size > 0) {
			Arrays.fill(previous, 0, size, null);
			size = 0;
		}
		cursor = -1;
	}

	private static boolean texturesOpen(TextureSetup ts) {
		if (ts == null) return false;
		GpuTextureView t0 = ts.texure0();
		if (t0 != null && t0.isClosed()) return false;
		GpuTextureView t1 = ts.texure1();
		if (t1 != null && t1.isClosed()) return false;
		GpuTextureView t2 = ts.texure2();
		return t2 == null || !t2.isClosed();
	}

	// Keep Object pipeline parameter so shared src/client mixins can pass @Coerce Object across 26.2 and 26.3.
	public GuiRenderer.Draw create(
		StagedVertexBuffer.Draw draw,
		Object pipeline,
		TextureSetup texture,
		ScreenRectangle scissor
	) {
		int index = cursor;
		boolean cache = index >= 0 && index < previous.length;
		if (cache) {
			cursor = index + 1;
			GuiRenderer.Draw hit = previous[index];
			if (hit != null
				&& hit.draw() == draw
				&& hit.pipeline() == pipeline
				&& hit.textureSetup() == texture
				&& Objects.equals(hit.scissorArea(), scissor)) {
				return hit;
			}
		}
		GuiRenderer.Draw created = new GuiRenderer.Draw(draw, (RenderPipeline) pipeline, texture, scissor);
		if (cache) {
			previous[index] = texturesOpen(texture) ? created : null;
		}
		return created;
	}
}
