package com.ephemera.render.instancing;

import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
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
	static final VertexFormat ENTITY = DefaultVertexFormat.NEW_ENTITY;

	private PipelineAccess() {}

	static Map<RenderType, List<SubmitNodeStorage.ModelSubmit<?>>> solid(ModelFeatureRenderer.Storage storage) {
		return storage.opaqueModelSubmits;
	}

	static Optional<BlendFunction> blend(RenderPipeline pipeline) {
		return pipeline.getBlendFunction();
	}

	static boolean writesDepth(RenderPipeline pipeline) {
		return pipeline.isWriteDepth();
	}

	static boolean depthEqual(RenderPipeline pipeline) {
		return pipeline.getDepthTestFunction() == DepthTestFunction.EQUAL_DEPTH_TEST;
	}

	static boolean depthNearest(RenderPipeline pipeline) {
		return pipeline.getDepthTestFunction() == DepthTestFunction.LEQUAL_DEPTH_TEST;
	}

	public static RenderPipeline derive(RenderPipeline base, Identifier location, Identifier vertexShader, Identifier fragmentShader, ShaderDefines defines,
			List<RenderPipeline.UniformDescription> uniforms, VertexFormat format) {
		return new RenderPipeline(location, vertexShader, fragmentShader, defines, base.getSamplers(), uniforms,
			base.getBlendFunction(), base.getDepthTestFunction(), base.getPolygonMode(), base.isCull(), base.isWriteColor(),
			base.isWriteAlpha(), base.isWriteDepth(), base.getColorLogic(), format, base.getVertexFormatMode(),
			base.getDepthBiasScaleFactor(), base.getDepthBiasConstant(), base.getSortKey()) {};
	}
}
