package com.ephemera.render.instancing;

import com.ephemera.platform.WorldTextRenderable;
import com.ephemera.render.culling.BlockStateCullingManager;
import com.ephemera.render.culling.DrawDistanceLimits;
import com.ephemera.render.fastwrite.FastVertexLayout;
import com.ephemera.render.fastwrite.VertexCopy;
import com.ephemera.render.gui.WorldPreparedTextCache;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

/** The writing on signs, for {@link StillModels}: laid out once, then copied. Render thread only. */
public final class StillText {
	/** What a sign asked the game to draw. */
	record Line(Matrix4f pose, float x, float y, FormattedCharSequence string, boolean dropShadow, Font.DisplayMode mode,
			int light, int color, int background, int outline) {}

	/** Glyphs that share a draw. */
	private record Mesh(RenderType type, FastVertexLayout layout, int[] data) {}

	/** One side of a sign. */
	static final class Side {
		private final Matrix4f pose;
		private final List<Mesh> meshes = new ArrayList<>(1);

		private Side(Matrix4f pose) {
			this.pose = pose;
		}
	}

	private static final Matrix4f MOVED = new Matrix4f();

	private StillText() {}

	/** Null when the text changes by itself or cannot be copied. */
	static @Nullable List<Side> record(List<Line> lines) {
		Font font = Minecraft.getInstance().font;
		List<Side> sides = new ArrayList<>(2);
		Glyphs glyphs = new Glyphs();
		try {
			Side side = null;
			for (Line line : lines) {
				// A player's face may still be loading.
				if (!line.string.accept((at, style, codePoint) -> !style.isObfuscated() && !(style.getFont() instanceof FontDescription.PlayerSprite))) return null;
				if (side == null || !side.pose.equals(line.pose)) {
					if (side != null && !glyphs.finish(side)) return null;
					sides.add(side = new Side(line.pose));
				}
				glyphs.pose = line.pose;
				glyphs.light = line.light;
				glyphs.mode = line.mode;
				if (line.outline == 0) {
					font.prepareText(line.string, line.x, line.y, line.color, line.dropShadow, false, line.background).visit(glyphs);
				} else {
					Font.PreparedText outline = font.prepare8xTextOutline(line.string, line.x, line.y, line.outline);
					Font.PreparedText text = font.prepareText(line.string, line.x, line.y, line.color, false, false, 0);
					glyphs.mode = Font.DisplayMode.NORMAL;
					outline.visit(glyphs);
					glyphs.mode = Font.DisplayMode.POLYGON_OFFSET;
					text.visit(glyphs);
				}
			}
			if (side != null && !glyphs.finish(side) || WorldPreparedTextCache.isDeferred()) return null;
		} finally {
			glyphs.close();
		}
		sides.removeIf(side -> side.meshes.isEmpty());
		return sides;
	}

	/** Lets the glyphs write their vertices, one buffer per render type. */
	private static final class Glyphs implements Font.GlyphVisitor {
		private final List<RenderType> types = new ArrayList<>(2);
		private final List<BufferBuilder> builders = new ArrayList<>(2);
		private final List<ByteBufferBuilder> memory = new ArrayList<>(2);
		private Matrix4f pose;
		private int light;
		private Font.DisplayMode mode;

		@Override
		public void acceptRenderable(TextRenderable glyph) {
			RenderType type = glyph.renderType(mode);
			int i = types.indexOf(type);
			if (i < 0) {
				i = types.size();
				types.add(type);
				ByteBufferBuilder bytes = new ByteBufferBuilder(4096);
				memory.add(bytes);
				builders.add(new BufferBuilder(bytes, type.primitiveTopology(), type.format()));
			}
			glyph.render(pose, builders.get(i), light, false);
		}

		private boolean finish(Side side) {
			for (int i = 0; i < types.size(); i++) {
				BufferBuilder builder = builders.get(i);
				FastVertexLayout layout = VertexCopy.textLayout(builder);
				if (layout == null) return false;
				try (MeshData mesh = builder.build()) {
					if (mesh == null) continue;
					ByteBuffer vertices = mesh.vertexBuffer().order(ByteOrder.nativeOrder());
					int[] data = new int[vertices.remaining() >> 2];
					vertices.asIntBuffer().get(data);
					side.meshes.add(new Mesh(types.get(i), layout, data));
				}
			}
			close();
			return true;
		}

		private void close() {
			for (ByteBufferBuilder bytes : memory) bytes.close();
			memory.clear();
			builders.clear();
			types.clear();
		}
	}

	/** Everything written in one render type. */
	private static final class Run extends WorldTextRenderable {
		private RenderType type;
		private Mesh[] meshes = new Mesh[16];
		private float[] offsets = new float[48];
		private int size;

		private void add(Mesh mesh, float x, float y, float z) {
			if (size == meshes.length) {
				meshes = java.util.Arrays.copyOf(meshes, size * 2);
				offsets = java.util.Arrays.copyOf(offsets, size * 6);
			}
			int at = size * 3;
			offsets[at] = x;
			offsets[at + 1] = y;
			offsets[at + 2] = z;
			meshes[size++] = mesh;
		}

		@Override
		public RenderType renderType(Font.DisplayMode mode) {
			return type;
		}

		@Override
		public void render(Matrix4fc pose, VertexConsumer consumer, int light, boolean flat) {
			for (int i = 0; i < size; i++) {
				Mesh mesh = meshes[i];
				VertexCopy.append(consumer, mesh.layout, mesh.data, offsets[i * 3], offsets[i * 3 + 1], offsets[i * 3 + 2]);
			}
		}
	}

	/** All still text of one frame, submitted as if it were a single line. */
	public static final class Frame implements FormattedCharSequence, Font.PreparedText {
		private final ArrayList<Run> used = new ArrayList<>();
		private final ArrayList<Run> spare = new ArrayList<>();

		void add(List<Side> sides, float x, float y, float z) {
			for (int i = 0, n = sides.size(); i < n; i++) {
				Side side = sides.get(i);
				Matrix4f pose = side.pose;
				MOVED.set(pose).m30(pose.m30() + x).m31(pose.m31() + y).m32(pose.m32() + z);
				if (BlockStateCullingManager.textFacingAway(MOVED) || DrawDistanceLimits.hidesSignText(MOVED)) continue;
				for (int j = 0, m = side.meshes.size(); j < m; j++) {
					Mesh mesh = side.meshes.get(j);
					run(mesh.type).add(mesh, x, y, z);
				}
			}
		}

		private Run run(RenderType type) {
			for (int i = 0, n = used.size(); i < n; i++) {
				if (used.get(i).type == type) return used.get(i);
			}
			Run run = spare.isEmpty() ? new Run() : spare.remove(spare.size() - 1);
			run.type = type;
			used.add(run);
			return run;
		}

		void submit(SubmitNodeCollector collector, PoseStack pose) {
			if (!used.isEmpty()) collector.submitText(pose, 0f, 0f, this, false, Font.DisplayMode.POLYGON_OFFSET, 0xF000F0, -1, 0, 0);
		}

		void clear() {
			for (int i = used.size() - 1; i >= 0; i--) {
				Run run = used.get(i);
				java.util.Arrays.fill(run.meshes, 0, run.size, null);
				run.size = 0;
				run.type = null;
				if (run.meshes.length <= 4096 && spare.size() < 32) spare.add(run);
			}
			used.clear();
		}

		@Override
		public boolean accept(FormattedCharSink sink) {
			return true;
		}

		@Override
		public void visit(Font.GlyphVisitor visitor) {
			for (int i = 0, n = used.size(); i < n; i++) visitor.acceptRenderable(used.get(i));
		}

		@Override
		public @Nullable ScreenRectangle bounds() {
			return null;
		}
	}
}
