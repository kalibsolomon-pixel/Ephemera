package com.ephemera.render.fastwrite;

import com.mojang.blaze3d.vertex.VertexConsumer;
import java.lang.reflect.Field;
import net.minecraft.client.renderer.SpriteCoordinateExpander;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class Wave23ReusableSpriteExpander263Test {
	private static TextureAtlasSprite fakeSprite(float u0, float u1, float v0, float v1) throws Exception {
		Field f = Unsafe.class.getDeclaredField("theUnsafe");
		f.setAccessible(true);
		Unsafe unsafe = (Unsafe) f.get(null);
		TextureAtlasSprite sprite = (TextureAtlasSprite) unsafe.allocateInstance(TextureAtlasSprite.class);
		setFloat(sprite, "u0", u0);
		setFloat(sprite, "u1", u1);
		setFloat(sprite, "v0", v0);
		setFloat(sprite, "v1", v1);
		return sprite;
	}

	private static void setFloat(Object target, String name, float value) throws Exception {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.setFloat(target, value);
	}

	@Test
	void matchesVanillaSpriteCoordinateExpanderAndClearsReferences() throws Exception {
		TextureAtlasSprite sprite = fakeSprite(0.125f, 0.375f, 0.25f, 0.75f);
		RecordingConsumer expected = new RecordingConsumer();
		RecordingConsumer actual = new RecordingConsumer();

		SpriteCoordinateExpander vanilla = new SpriteCoordinateExpander(expected, sprite);
		ReusableSpriteExpander reusable = new ReusableSpriteExpander().bind(actual, sprite);

		assertSame(actual, reusable.ephemera$delegate());
		assertSame(sprite, reusable.ephemera$sprite());

		vanilla.addVertex(1f, 2f, 3f).setColor(0xAABBCCDD).setUv(0.5f, 0.25f).setUv1(1, 2).setUv2(3, 4).setNormal(0f, 1f, 0f);
		reusable.addVertex(1f, 2f, 3f).setColor(0xAABBCCDD).setUv(0.5f, 0.25f).setUv1(1, 2).setUv2(3, 4).setNormal(0f, 1f, 0f);
		assertEquals(expected.lastU, actual.lastU);
		assertEquals(expected.lastV, actual.lastV);
		assertEquals(expected.lastColor, actual.lastColor);

		vanilla.addVertex(4f, 5f, 6f, 0x11223344, 0.75f, 0.5f, 7, 8, 1f, 0f, 0f);
		reusable.addVertex(4f, 5f, 6f, 0x11223344, 0.75f, 0.5f, 7, 8, 1f, 0f, 0f);
		assertEquals(expected.lastU, actual.lastU);
		assertEquals(expected.lastV, actual.lastV);
		assertEquals(expected.lastColor, actual.lastColor);

		reusable.clear();
		assertNull(reusable.ephemera$delegate());
		assertNull(reusable.ephemera$sprite());
	}

	private static final class RecordingConsumer implements VertexConsumer {
		float lastU, lastV;
		int lastColor;

		@Override public VertexConsumer addVertex(float x, float y, float z) { return this; }
		@Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
		@Override public VertexConsumer setColor(int color) { this.lastColor = color; return this; }
		@Override public VertexConsumer setUv(float u, float v) { this.lastU = u; this.lastV = v; return this; }
		@Override public VertexConsumer setUv1(int u, int v) { return this; }
		@Override public VertexConsumer setUv2(int u, int v) { return this; }
		@Override public VertexConsumer setUv3(float u, float v) { return this; }
		@Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
		@Override public VertexConsumer setLineWidth(float width) { return this; }

		@Override
		public void addVertex(float x, float y, float z, int color, float u, float v,
				int overlay, int light, float nx, float ny, float nz) {
			this.lastColor = color;
			this.lastU = u;
			this.lastV = v;
		}
	}
}
