package com.ephemera.render.engine;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.backend.InternalRenderPass;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;

/**
 * Records a feature group's consecutive draws into one render pass instead of one each. Names,
 * items and armor of a crowd are dozens of draws onto the same picture. Minecraft 26.3 does this
 * itself. Render thread only.
 */
public final class DrawRun {
	private static final InternalRenderPass.Label LABEL = () -> "Immediate draws";
	private static int gate = -1;
	private static RenderPass pass;
	private static GpuTextureView color;
	private static GpuTextureView depth;
	private static boolean scissor;

	private DrawRun() {}

	public static void draw(PreparedRenderType type, StagedVertexBuffer.ExecuteInfo info) {
		if (gate < 0) {
			gate = ClientMixinIntrospection.hasForeignMethodHooks(PreparedRenderType.class)
				|| ClientMixinIntrospection.hasForeignMethodHooks(RenderTypeFeatureRenderer.class) ? 0 : 1;
		}
		if (gate == 0 || !RenderSystem.isOnRenderThread()) {
			type.drawFromBuffer(info);
			return;
		}
		boolean recorded = false;
		try {
			record(type, info);
			recorded = true;
		} finally {
			if (!recorded) end();
		}
	}

	private static void record(PreparedRenderType type, StagedVertexBuffer.ExecuteInfo info) {
		RenderTarget target = type.outputTarget().getRenderTarget();
		GpuTextureView colorView = RenderSystem.outputColorTextureOverride != null
			? RenderSystem.outputColorTextureOverride : target.getColorTextureView();
		GpuTextureView depthView = !target.useDepth ? null
			: RenderSystem.outputDepthTextureOverride != null ? RenderSystem.outputDepthTextureOverride
			: target.getDepthTextureView();
		if (pass == null || color != colorView || depth != depthView) {
			end();
			pass = RenderSystem.getDevice().createCommandEncoder()
				.createRenderPass(LABEL, colorView, Optional.empty(), depthView, OptionalDouble.empty());
			color = colorView;
			depth = depthView;
			scissor = false;
			RenderSystem.bindDefaultUniforms(pass);
		}
		RenderPass current = pass;
		current.setPipeline(type.pipeline());
		ScissorState area = type.scissorState();
		if (area.enabled()) {
			current.enableScissor(area.x(), area.y(), area.width(), area.height());
			scissor = true;
		} else if (scissor) {
			current.disableScissor();
			scissor = false;
		}
		current.setUniform("DynamicTransforms", type.dynamicTransforms());
		current.setVertexBuffer(0, info.vertexBuffer().slice());
		List<PreparedRenderType.Texture> textures = type.textures();
		for (int i = 0, n = textures.size(); i < n; i++) {
			PreparedRenderType.Texture texture = textures.get(i);
			current.bindTexture(texture.name(), texture.textureView(), texture.sampler());
		}
		current.setIndexBuffer(info.indexBuffer(), info.indexType());
		current.drawIndexed(info.indexCount(), 1, info.firstIndex(), info.baseVertex(), 0);
	}

	/** Has to run before anything else opens a pass. */
	public static void end() {
		RenderPass open = pass;
		if (open != null) {
			pass = null;
			color = depth = null;
			open.close();
		}
	}
}
