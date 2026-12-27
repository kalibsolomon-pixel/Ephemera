package com.ephemera.render.terrain;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.instancing.PipelineAccess;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuSampler;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;

/** Terrain shaders that look like the game's and cost less. A resource pack's own shaders stay in use. */
public final class TerrainShaders {
	private static final Identifier SHADER = Identifier.fromNamespaceAndPath("ephemera", "core/terrain");
	private static final Identifier VERTEX_RESOURCE = Identifier.fromNamespaceAndPath("ephemera", "shaders/core/terrain.vsh");
	private static final Identifier FRAGMENT_RESOURCE = Identifier.fromNamespaceAndPath("ephemera", "shaders/core/terrain.fsh");
	/** What the shaders here stand in for. */
	private static final List<String> GAME_SHADERS = List.of("core/terrain.vsh", "core/terrain.fsh", "include/chunksection.glsl",
		"include/globals.glsl", "include/projection.glsl", "include/fog.glsl", "include/sample_lightmap.glsl");
	private static final int FILTERS = TextureFilteringMethod.values().length;

	private static final @Nullable RenderPipeline[] PIPELINES = new RenderPipeline[ChunkSectionLayer.values().length * FILTERS];
	private static @Nullable Boolean usable;

	private TerrainShaders() {}

	/** The pipeline to draw a layer with. Render thread. */
	public static RenderPipeline of(ChunkSectionLayer layer, GpuSampler sampler) {
		RenderPipeline base = layer.pipeline();
		if (usable == null) {
			if (!enabled() || replaced(GAME_SHADERS)) {
				usable = false;
			} else if (!hasOwnShaders()) {
				LoggerFactory.getLogger("Ephemera/Terrain").info(
					"Ephemera terrain shader resources are unavailable (install Fabric API to load mod assets on this version); using vanilla terrain pipelines");
				usable = false;
			} else {
				usable = true;
			}
		}
		if (!usable) return base;
		// The sampler and the option change together, except for the frame in between.
		TextureFilteringMethod filter = sampler.getMaxAnisotropy() > 1 ? TextureFilteringMethod.ANISOTROPIC
			: Minecraft.getInstance().options.textureFiltering().get() == TextureFilteringMethod.RGSS ? TextureFilteringMethod.RGSS
			: TextureFilteringMethod.NONE;
		int index = layer.ordinal() * FILTERS + filter.ordinal();
		RenderPipeline pipeline = PIPELINES[index];
		if (pipeline == null) PIPELINES[index] = pipeline = derive(base, filter);
		return pipeline;
	}

	private static boolean enabled() {
		return !otherRenderer() && EphemeraCommon.config().terrainEngineEnabled && Boolean.parseBoolean(System.getProperty("ephemera.terrain.shaders", "true"));
	}

	/** Mods that draw the terrain themselves or swap the game's shaders. */
	static boolean otherRenderer() {
		FabricLoader loader = FabricLoader.getInstance();
		for (String mod : new String[] {"sodium", "embeddium", "iris", "oculus", "vulkanmod", "canvas", "nvidium", "distanthorizons"}) {
			if (loader.isModLoaded(mod)) return true;
		}
		return false;
	}

	/** Whether Ephemera's own terrain shaders are present in the active resource packs. */
	private static boolean hasOwnShaders() {
		var resources = Minecraft.getInstance().getResourceManager();
		return resources.getResource(VERTEX_RESOURCE).isPresent()
			&& resources.getResource(FRAGMENT_RESOURCE).isPresent();
	}

	/** Whether a resource pack or mod has its own version of one of the files. */
	static boolean replaced(List<String> shaders) {
		for (String path : shaders) {
			for (Resource resource : Minecraft.getInstance().getResourceManager()
					.getResourceStack(Identifier.withDefaultNamespace("shaders/" + path))) {
				if (!"vanilla".equals(resource.sourcePackId())) return true;
			}
		}
		return false;
	}

	private static RenderPipeline derive(RenderPipeline base, TextureFilteringMethod filter) {
		ShaderDefines.Builder defines = ShaderDefines.builder();
		base.getShaderDefines().values().forEach(defines::define);
		base.getShaderDefines().flags().forEach(defines::define);
		if (filter != TextureFilteringMethod.NONE) defines.define(filter.name());
		RenderPipeline pipeline = PipelineAccess.derive(base,
			Identifier.fromNamespaceAndPath("ephemera", base.getLocation().getPath() + "/" + filter.name().toLowerCase(Locale.ROOT)),
			SHADER, SHADER, defines.build(), base.getUniforms(), base.getVertexFormat());
		if (RenderSystem.getDevice().precompilePipeline(pipeline).isValid()) return pipeline;
		LoggerFactory.getLogger("Ephemera/Terrain").warn("The terrain shader for {} does not compile here; keeping the game's", base.getLocation());
		return base;
	}

	static void onResourceReload() {
		usable = null;
		Arrays.fill(PIPELINES, null);
	}
}
