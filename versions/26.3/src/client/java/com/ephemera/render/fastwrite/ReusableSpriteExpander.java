package com.ephemera.render.fastwrite;

import com.ephemera.render.fastwrite.FastVertexBuffer.SpriteExpander;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;

/**
 * Reusable render-thread {@link VertexConsumer} mirroring {@code SpriteCoordinateExpander} for
 * {@link TextureAtlasSprite} UV remapping while exposing {@link SpriteExpander} so
 * {@link FastCuboidWriter} and {@link FastQuadWriter} unwrap directly to the underlying
 * {@code BufferBuilder}.
 */
public final class ReusableSpriteExpander implements VertexConsumer, SpriteExpander {
	private VertexConsumer delegate;
	private TextureAtlasSprite sprite;

	public ReusableSpriteExpander bind(VertexConsumer delegate, TextureAtlasSprite sprite) {
		this.delegate = delegate;
		this.sprite = sprite;
		return this;
	}

	public void clear() {
		this.delegate = null;
		this.sprite = null;
	}

	@Override
	public VertexConsumer ephemera$delegate() {
		return this.delegate;
	}

	@Override
	public TextureAtlasSprite ephemera$sprite() {
		return this.sprite;
	}

	@Override
	public VertexConsumer addVertex(float x, float y, float z) {
		this.delegate.addVertex(x, y, z);
		return this;
	}

	@Override
	public VertexConsumer setColor(int r, int g, int b, int a) {
		this.delegate.setColor(r, g, b, a);
		return this;
	}

	@Override
	public VertexConsumer setColor(int color) {
		this.delegate.setColor(color);
		return this;
	}

	@Override
	public VertexConsumer setUv(float u, float v) {
		this.delegate.setUv(this.sprite.getU(u), this.sprite.getV(v));
		return this;
	}

	@Override
	public VertexConsumer setUv1(int u, int v) {
		this.delegate.setUv1(u, v);
		return this;
	}

	@Override
	public VertexConsumer setUv2(int u, int v) {
		this.delegate.setUv2(u, v);
		return this;
	}

	@Override
	public VertexConsumer setUv3(float u, float v) {
		this.delegate.setUv3(u, v);
		return this;
	}

	@Override
	public VertexConsumer setNormal(float x, float y, float z) {
		this.delegate.setNormal(x, y, z);
		return this;
	}

	@Override
	public VertexConsumer setLineWidth(float width) {
		this.delegate.setLineWidth(width);
		return this;
	}

	@Override
	public void addVertex(float x, float y, float z, int color, float u, float v,
			int overlay, int light, float nx, float ny, float nz) {
		this.delegate.addVertex(x, y, z, color, this.sprite.getU(u), this.sprite.getV(v),
			overlay, light, nx, ny, nz);
	}

	@Override
	public void putBakedQuad(PoseStack.Pose pose, BakedQuad quad, QuadInstance instance) {
		if (!FastQuadWriter.write(this, pose, quad, instance)) {
			VertexConsumer.super.putBakedQuad(pose, quad, instance);
		}
	}
}
