package com.ephemera.render.gui;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import org.joml.Matrix3x2f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GuiElementOrderTest {
	private static final class View extends GpuTextureView {
		View() { super(null, 0, 1); }
		@Override public void close() {}
		@Override public boolean isClosed() { return false; }
	}

	private record StubElement(
		int id,
		ScreenRectangle scissorArea,
		RenderPipeline pipeline,
		TextureSetup textureSetup
	) implements GuiElementRenderState {
		@Override public void buildVertices(VertexConsumer consumer) {}
		@Override public ScreenRectangle bounds() { return null; }
	}

	@Test
	void fastSortAndStableKeySortMatchVanillaComparatorWithExactStability() {
		RenderPipeline[] pipelines = {
			RenderPipelines.GUI,
			RenderPipelines.GUI_TEXTURED,
			RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA,
			RenderPipelines.GUI_TEXT_HIGHLIGHT
		};
		TextureSetup[] textures = {
			null,
			TextureSetup.noTexture(),
			new TextureSetup(new View(), null, null, null, null, null),
			new TextureSetup(new View(), null, null, null, null, null),
			new TextureSetup(new View(), null, null, null, null, null)
		};
		ScreenRectangle[] scissors = {
			null,
			new ScreenRectangle(0, 0, 100, 100),
			new ScreenRectangle(10, 20, 50, 40),
			new ScreenRectangle(10, 20, 60, 40)
		};
		Random rng = new Random(0x6010ED3EL);
		int[] scratchPipe = new int[64];
		long[] scratchTex = new long[64];
		int[] scratchOrder = new int[64];

		for (int round = 0; round < 300; round++) {
			int n = round < 10 ? round : rng.nextInt(80);
			boolean uniformScissor = rng.nextBoolean();
			ScreenRectangle fixedScissor = scissors[rng.nextInt(scissors.length)];
			List<GuiElementRenderState> input = new ArrayList<>(n);
			for (int i = 0; i < n; i++) {
				ScreenRectangle sc = uniformScissor ? fixedScissor : scissors[rng.nextInt(scissors.length)];
				RenderPipeline pl = pipelines[rng.nextInt(pipelines.length)];
				TextureSetup tx = textures[rng.nextInt(textures.length)];
				input.add(new StubElement(i, sc, pl, tx));
			}

			List<GuiElementRenderState> expected = new ArrayList<>(input);
			expected.sort(GuiElementOrder.INSTANCE);

			List<GuiElementRenderState> actual = new ArrayList<>(input);
			GuiElementOrder.sort(actual);
			assertEquals(expected.size(), actual.size());
			for (int i = 0; i < n; i++) {
				assertSame(expected.get(i), actual.get(i), "round=" + round + " index=" + i);
			}

			if (n <= 64) {
				List<GuiElementRenderState> keySorted = new ArrayList<>(input);
				boolean ok = GuiElementOrder.sortSmallSinglePass(
					keySorted, n, scratchPipe, scratchTex, scratchOrder);
				if (uniformScissor) {
					assertTrue(ok, "uniform scissor round=" + round);
					for (int i = 0; i < n; i++) {
						assertSame(expected.get(i), keySorted.get(i), "keySort round=" + round + " index=" + i);
					}
				} else if (ok) {
					for (int i = 0; i < n; i++) {
						assertSame(expected.get(i), keySorted.get(i), "mixed->uniform round=" + round + " index=" + i);
					}
				}
			}
		}
	}

	@Test
	void textBatcherPreservesTranslationAndIdentityMatrixProperties() {
		GuiTextBatcher batcher = new GuiTextBatcher();
		Matrix4f captured = new Matrix4f();
		int[] capturedProps = new int[1];
		TextRenderable captureGlyph = new TextRenderable() {
			@Override
			public void render(Matrix4fc mat, VertexConsumer consumer, int light, boolean flat) {
				captured.set(mat);
				capturedProps[0] = mat.properties();
			}
			@Override public RenderType renderType(Font.DisplayMode mode) { return null; }
			@Override public GpuTextureView textureView() { return null; }
			@Override public RenderPipeline guiPipeline() { return RenderPipelines.GUI; }
			@Override public float left() { return 0; }
			@Override public float top() { return 0; }
			@Override public float right() { return 0; }
			@Override public float bottom() { return 0; }
		};
		batcher.glyphs[0] = captureGlyph;
		batcher.glyphCount = 1;
		GuiTextBatcher.Run run = batcher.new Run();

		// 1. Identity pose + zero offset -> PROPERTY_IDENTITY
		run.set(new Matrix3x2f(), 0, 0, null, RenderPipelines.GUI, TextureSetup.noTexture(), 0, 1);
		run.buildVertices(null);
		assertTrue((capturedProps[0] & Matrix4fc.PROPERTY_IDENTITY) != 0);
		assertEquals(new Matrix4f().identity(), captured);

		// 2. Pure translation pose + origin offset -> PROPERTY_TRANSLATION with exact combined offset
		Matrix3x2f translated = new Matrix3x2f().translation(12.5f, 34.0f);
		run.set(translated, 100, 200, null, RenderPipelines.GUI, TextureSetup.noTexture(), 0, 1);
		run.buildVertices(null);
		assertTrue((capturedProps[0] & Matrix4fc.PROPERTY_TRANSLATION) != 0);
		Matrix4f expectedTrans = new Matrix4f().identity().mul(translated).translate(100, 200, 0.0f);
		assertEquals(expectedTrans, captured);

		// 3. Scaled/rotated pose -> exact parity with vanilla mul + translate
		Matrix3x2f scaled = new Matrix3x2f().translation(5.0f, 8.0f).scale(2.0f, 1.5f).rotate(0.25f);
		run.set(scaled, 10, 20, null, RenderPipelines.GUI, TextureSetup.noTexture(), 0, 1);
		run.buildVertices(null);
		assertFalse((capturedProps[0] & Matrix4fc.PROPERTY_IDENTITY) != 0);
		Matrix4f expectedScaled = new Matrix4f().identity().mul(scaled).translate(10, 20, 0.0f);
		assertEquals(expectedScaled, captured);
	}
}
