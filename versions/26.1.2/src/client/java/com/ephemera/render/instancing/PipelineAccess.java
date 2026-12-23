package com.ephemera.render.instancing;

import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.CompareOp;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;

/** What the two games keep in different places. */
public final class PipelineAccess {
	static final VertexFormat ENTITY = DefaultVertexFormat.ENTITY;

	private PipelineAccess() {}

	static Map<RenderType, List<SubmitNodeStorage.ModelSubmit<?>>> solid(ModelFeatureRenderer.Storage storage) {
		return storage.solidModelSubmits;
	}

	static Optional<BlendFunction> blend(RenderPipeline pipeline) {
		return pipeline.getColorTargetState().blendFunction();
	}

	static boolean writesDepth(RenderPipeline pipeline) {
		return pipeline.getDepthStencilState() != null && pipeline.getDepthStencilState().writeDepth();
	}

	static boolean depthEqual(RenderPipeline pipeline) {
		return pipeline.getDepthStencilState() != null && pipeline.getDepthStencilState().depthTest() == CompareOp.EQUAL;
	}

	static boolean depthNearest(RenderPipeline pipeline) {
		return pipeline.getDepthStencilState() != null && pipeline.getDepthStencilState().depthTest() == CompareOp.LESS_THAN_OR_EQUAL;
	}

	public static RenderPipeline derive(RenderPipeline base, Identifier location, Identifier vertexShader, Identifier fragmentShader, ShaderDefines defines,
			List<RenderPipeline.UniformDescription> uniforms, VertexFormat format) {
		return new RenderPipeline(location, vertexShader, fragmentShader, defines, base.getSamplers(), uniforms,
			base.getColorTargetState(), base.getDepthStencilState(), base.getPolygonMode(), base.isCull(), format,
			base.getVertexFormatMode(), base.getSortKey()) {};
	}
}
