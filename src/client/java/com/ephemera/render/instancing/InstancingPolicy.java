package com.ephemera.render.instancing;

import com.ephemera.EphemeraCommon;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * When the GPU-instanced model and particle paths may run.
 *
 * <p>Both stand down for Iris and Oculus, when a resource pack replaces any vanilla shader or
 * include the instanced vertex shaders mirror, and after a failure (pipeline compile, buffer
 * allocation, capture), which falls back to the CPU path for the rest of the session. The first
 * instanced draw on each backend is logged once, so a log proves the path is active.
 */
public final class InstancingPolicy {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/Instancing");
	private static final List<String> ENTITY_SHADERS = List.of(
		"shaders/core/entity.vsh", "shaders/core/entity.fsh", "shaders/include/light.glsl", "shaders/include/fog.glsl",
		"shaders/include/dynamictransforms.glsl", "shaders/include/projection.glsl",
		"shaders/include/sample_lightmap.glsl", "shaders/include/globals.glsl");
	private static final List<String> ITEM_SHADERS = List.of(
		"shaders/core/item.vsh", "shaders/core/item.fsh");
	private static final List<String> GLINT_SHADERS = List.of("shaders/core/glint.vsh");
	private static final List<String> PARTICLE_SHADERS = List.of(
		"shaders/core/particle.vsh", "shaders/core/particle.fsh", "shaders/include/fog.glsl",
		"shaders/include/dynamictransforms.glsl", "shaders/include/projection.glsl",
		"shaders/include/sample_lightmap.glsl");

	private static volatile int shaderModGate = -1;
	private static volatile boolean modelsFailed;
	private static volatile boolean particlesFailed;
	private static boolean overridesChecked;
	private static boolean entityShadersOverridden;
	private static boolean itemShadersOverridden;
	private static boolean particleShadersOverridden;
	private static boolean glintShadersOverridden;
	private static final Set<String> LOGGED_MODELS = new HashSet<>();
	private static final Set<String> LOGGED_PARTICLES = new HashSet<>();
	private static final Set<String> LOGGED_PIPELINES = new HashSet<>();
	/** {@code -Dephemera.instancing.trace=true}: log each distinct stand-down reason once. Guard calls with it. */
	public static final boolean TRACE = Boolean.getBoolean("ephemera.instancing.trace");
	private static final Set<String> TRACED = new HashSet<>();

	private InstancingPolicy() {}

	public static boolean modelsEnabled() {
		if (!EphemeraCommon.config().entityGpuInstancing || modelsFailed || shaderModLoaded()) {
			if (TRACE) trace("models: config, earlier failure or shader mod");
			return false;
		}
		checkOverrides();
		if (entityShadersOverridden || !InstancedGpu.available()) {
			if (TRACE) trace("models: shader override or no device");
			return false;
		}
		return true;
	}

	/** True when uniform held items may use the GPU-instanced path (stands down if item shaders are overridden). */
	public static boolean itemsEnabled() {
		return modelsEnabled() && !itemShadersOverridden;
	}

	/** A pack that replaces core/item shaders keeps item pipelines on the CPU path at classification time. */
	static boolean itemShadersVanilla() {
		checkOverrides();
		return overridesChecked && !itemShadersOverridden;
	}

	/** A pack that moves the glint's vertices keeps it, and the armor under it, on the CPU path. */
	static boolean glintShaderVanilla() {
		checkOverrides();
		return overridesChecked && !glintShadersOverridden;
	}

	public static boolean particlesEnabled() {
		if (!EphemeraCommon.config().particleGpuInstancing || particlesFailed || shaderModLoaded()) {
			if (TRACE) trace("particles: config, earlier failure or shader mod");
			return false;
		}
		checkOverrides();
		if (particleShadersOverridden || !InstancedGpu.available()) {
			if (TRACE) trace("particles: shader override or no device");
			return false;
		}
		return true;
	}

	public static void disableModels(String reason, Throwable error) {
		if (!modelsFailed) {
			modelsFailed = true;
			LOGGER.warn("GPU-instanced models disabled, using the CPU path: {}", reason, error);
		}
	}

	public static void disableModels(String reason) {
		if (!modelsFailed) {
			modelsFailed = true;
			LOGGER.warn("GPU-instanced models disabled, using the CPU path: {}", reason);
		}
	}

	public static void disableParticles(String reason, Throwable error) {
		if (!particlesFailed) {
			particlesFailed = true;
			LOGGER.warn("GPU-instanced particles disabled, using the CPU path: {}", reason, error);
		}
	}

	public static void disableParticles(String reason) {
		if (!particlesFailed) {
			particlesFailed = true;
			LOGGER.warn("GPU-instanced particles disabled, using the CPU path: {}", reason);
		}
	}

	/** Resource reload: re-check shader overrides and allow another attempt after a failure. */
	public static void onResourceReload() {
		overridesChecked = false;
		modelsFailed = false;
		particlesFailed = false;
		LOGGED_PIPELINES.clear();
		InstancedGpu.onResourceReload();
		ParticleGpuSnapshot.invalidateAll();
	}

	public static void logModelDraw(String backend, int instances, int batches) {
		if (!LOGGED_MODELS.contains(backend) && LOGGED_MODELS.add(backend)) {
			LOGGER.info("GPU-instanced models active on {} ({} instances in {} draws)", backend, instances, batches);
		}
	}

	private static long nextParticleSample;

	public static void logParticleDraw(String backend, ParticleGpuFrame.Run run) {
		boolean first = !LOGGED_PARTICLES.contains(backend) && LOGGED_PARTICLES.add(backend);
		if (first || (TRACE && ParticleGpuFrame.frame() >= nextParticleSample)) {
			nextParticleSample = ParticleGpuFrame.frame() + 600;
			int firstRecord = run.snapshot.sourceIndex(run.direct ? run.start : ParticleGpuFrame.visible()[run.start]);
			LOGGER.info("GPU-instanced particles active on {} ({} particles in one draw, first type {}, direct={})",
				backend, run.count, run.snapshot.owner[firstRecord].getClass().getSimpleName(), run.direct);
		}
	}

	/** One render pipeline has no instanced variant; its draws keep the CPU path. Logged once. */
	public static void pipelineUnavailable(String kind, String pipeline, Throwable error) {
		if (LOGGED_PIPELINES.add(kind + " " + pipeline)) {
			if (error != null) {
				LOGGER.warn("No {} variant of {}; it keeps the CPU path", kind, pipeline, error);
			} else {
				LOGGER.warn("No {} variant of {}; it keeps the CPU path", kind, pipeline);
			}
		}
	}

	/** With {@code -Dephemera.instancing.trace=true}, logs each distinct reason a path stood down once. */
	public static void trace(String reason) {
		if (TRACE && TRACED.add(reason)) {
			LOGGER.info("Instancing stand-down: {}", reason);
		}
	}

	private static boolean shaderModLoaded() {
		int gate = shaderModGate;
		if (gate < 0) {
			FabricLoader loader = FabricLoader.getInstance();
			gate = loader.isModLoaded("iris") || loader.isModLoaded("oculus") ? 1 : 0;
			shaderModGate = gate;
		}
		return gate == 1;
	}

	private static void checkOverrides() {
		if (overridesChecked) {
			return;
		}
		Minecraft minecraft = Minecraft.getInstance();
		ResourceManager resources = minecraft != null ? minecraft.getResourceManager() : null;
		if (resources == null) {
			return;
		}
		overridesChecked = true;
		entityShadersOverridden = anyOverridden(resources, ENTITY_SHADERS);
		itemShadersOverridden = anyOverridden(resources, ITEM_SHADERS);
		particleShadersOverridden = anyOverridden(resources, PARTICLE_SHADERS);
		glintShadersOverridden = anyOverridden(resources, GLINT_SHADERS);
		if (entityShadersOverridden || particleShadersOverridden) {
			LOGGER.info("Resource packs replace vanilla shaders; GPU instancing stands down (models: {}, particles: {})",
				entityShadersOverridden, particleShadersOverridden);
		}
	}

	private static boolean anyOverridden(ResourceManager resources, List<String> paths) {
		for (String path : paths) {
			List<Resource> stack = resources.getResourceStack(Identifier.withDefaultNamespace(path));
			for (Resource resource : stack) {
				if (!"vanilla".equals(resource.sourcePackId())) {
					return true;
				}
			}
		}
		return false;
	}
}
