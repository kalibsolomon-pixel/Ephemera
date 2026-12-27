package com.ephemera.render.instancing;

import com.ephemera.core.render.InstanceRecordLayout;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.fastwrite.CachedItemQuadList;
import com.ephemera.render.terrain.VisibleSpriteTracker;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.List;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.world.item.ItemDisplayContext;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * GPU instancing for uniform third-person held items and their {@code FoilType.STANDARD}
 * depth-EQUAL enchantment glint inside {@link ItemFeatureRenderer}.
 *
 * <p>Reuses {@link ModelInstancing.Cycle}, {@link ModelInstancing.Plan}, the shared
 * {@link ModelGeometryCache} vertex arena, and {@link InstancedGpu#drawModels}: each held item
 * writes a single 96-byte (6-texel) instance record instead of transforming 40-180 quads on the
 * CPU. Main surface and standard foil are strictly all-or-nothing per submit so CPU vertices and
 * GPU glint can never split across depth-EQUAL passes. Render thread only.
 */
public final class ItemInstancing {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/Instancing");
	// Avoid opening an extra GPU render pass + instance-buffer upload for tiny item counts (1-5
	// submits, e.g. 1v1 duels or survival), where CPU FastQuadWriter already merges into the
	// vanilla item BufferSource draw with lower fixed overhead.
	private static final int MIN_SUBMITS_FOR_INSTANCING = 6;
	private static final ReferenceOpenHashSet<ItemFeatureRenderer.Submit> CAPTURED = new ReferenceOpenHashSet<>(64);
	private static ModelInstancing.@Nullable Plan currentPlan;
	private static ModelInstancing.@Nullable Cycle currentCycle;
	private static volatile int itemRendererClean = -1;
	private static boolean loggedActive;

	private ItemInstancing() {}

	private static boolean isItemRendererClean() {
		int clean = itemRendererClean;
		if (clean < 0) {
			clean = ClientMixinIntrospection.hasForeignMethodHooks(ItemFeatureRenderer.class) ? 0 : 1;
			itemRendererClean = clean;
		}
		return clean == 1;
	}

	@FunctionalInterface
	interface BatchResolver {
		ModelInstancing.Batch resolve(ModelInstancing.Plan plan, ModelInstancing.Cycle cycle,
			RenderType type, ModelGeometry geometry);
	}

	@FunctionalInterface
	interface SinglePoseWriter {
		void write(com.mojang.blaze3d.vertex.PoseStack.Pose pose, long address, int argbColor,
			int lightCoords, int overlayCoords);
	}

	/** Clears a plan if active/non-empty when bypassing group setup for tiny submit counts. */
	public static void clearPlanIfNeeded(ModelInstancing.@Nullable Plan plan) {
		if (!CAPTURED.isEmpty()) {
			CAPTURED.clear();
		}
		if (plan != null && (!plan.isEmpty() || plan.active)) {
			plan.clear();
		}
	}

	/** Called at {@code ItemFeatureRenderer.buildGroup} HEAD. */
	public static void beginGroup(ModelInstancing.Cycle cycle, ModelInstancing.@Nullable Plan plan,
			boolean canReorder, List<ItemFeatureRenderer.Submit> submits) {
		currentPlan = null;
		currentCycle = null;
		if (!CAPTURED.isEmpty()) {
			CAPTURED.clear();
		}
		if (plan == null) {
			return;
		}
		if (submits.size() < MIN_SUBMITS_FOR_INSTANCING) {
			if (!plan.isEmpty() || plan.active) {
				plan.clear();
			}
			return;
		}
		plan.clear();
		cycle.begin();
		if (!ModelInstancing.isDrawHookPresent()
				|| !InstancingPolicy.itemsEnabled()
				|| !InstancedGpu.hasUploadCapacity()
				|| !canReorder
				|| !InstancedGpu.supportsItemInstancing()
				|| !isItemRendererClean()) {
			return;
		}
		plan.active = true;
		plan.strict = false;
		currentPlan = plan;
		currentCycle = cycle;
	}

	/** Called in {@code ItemFeatureRenderer.buildGroup} {@code finally}. */
	public static void endGroup() {
		if (!CAPTURED.isEmpty()) {
			CAPTURED.clear();
		}
		currentPlan = null;
		currentCycle = null;
	}

	/**
	 * Attempts to GPU-instance a held item submit (and its {@code STANDARD} foil atomically when
	 * enchanted). Returns {@code true} if fully captured (caller skips CPU emission for both main
	 * and foil), or {@code false} leaving both passes untouched on the CPU path.
	 */
	public static boolean tryCaptureMain(ItemFeatureRenderer.Submit submit, boolean trackSprites) {
		ModelInstancing.Plan plan = currentPlan;
		ModelInstancing.Cycle cycle = currentCycle;
		if (plan == null || cycle == null) {
			return false;
		}
		if (submit.outlineColor() != 0) {
			return false;
		}
		ItemDisplayContext ctx = submit.displayContext();
		if (ctx != ItemDisplayContext.THIRD_PERSON_RIGHT_HAND && ctx != ItemDisplayContext.THIRD_PERSON_LEFT_HAND) {
			return false;
		}
		ItemStackRenderState.FoilType foilType = submit.foilType();
		if (foilType != ItemStackRenderState.FoilType.NONE && foilType != ItemStackRenderState.FoilType.STANDARD) {
			return false;
		}
		if (!(submit.quads() instanceof CachedItemQuadList cached)) {
			return false;
		}
		ModelGeometry geometry = ItemGeometryCache.geometry(cached);
		if (geometry == null) {
			return false;
		}
		CachedItemQuadList.MaterialRuns runs = cached.itemRuns();
		RenderType baseType = runs.types[0];
		if (!InstancedGpu.isMainTarget(baseType)
				|| !InstancedGpu.isItemRenderType(baseType)
				|| InstancedGpu.classify(baseType) != ModelInstancing.INSTANCEABLE) {
			return false;
		}
		boolean hasFoil = foilType == ItemStackRenderState.FoilType.STANDARD;
		RenderType glintType = null;
		if (hasFoil) {
			glintType = InstancedGpu.standardItemGlintType();
			if (glintType == null || InstancedGpu.classify(glintType) != ModelInstancing.GLINT) {
				return false;
			}
		}
		// Resolve single uniform ARGB tint color; multi-color tinted items fall back to CPU.
		int[] tintIndices = cached.tintIndices();
		int[] tintLayers = submit.tintLayers();
		int uniformColor = -1;
		if (tintIndices != null && tintLayers != null && tintLayers.length > 0) {
			int firstColor = layerColor(tintLayers, tintIndices[0]);
			for (int i = 1; i < tintIndices.length; i++) {
				if (layerColor(tintLayers, tintIndices[i]) != firstColor) {
					return false;
				}
			}
			uniformColor = firstColor;
		}
		// All-or-nothing texel budget reservation for both base and foil before modifying any batch.
		int texels = geometry.instanceTexels();
		int neededTexels = hasFoil ? texels * 2 : texels;
		if (cycle.texels() + neededTexels > InstancedGpu.maxInstanceTexels()) {
			return false;
		}
		return captureTransaction(submit, baseType, glintType, geometry, uniformColor, hasFoil,
			trackSprites ? cached : null, ModelInstancing::batchFor, ModelPoseCapture::writeSinglePose);
	}

	/** Package-private test seam to open a group with explicit {@link ModelInstancing.Plan}/{@link ModelInstancing.Cycle}. */
	static void beginGroupForTest(ModelInstancing.Cycle cycle, ModelInstancing.Plan plan) {
		if (!CAPTURED.isEmpty()) {
			CAPTURED.clear();
		}
		plan.clear();
		cycle.begin();
		plan.active = true;
		plan.strict = false;
		currentPlan = plan;
		currentCycle = cycle;
	}

	static boolean captureTransaction(
		ItemFeatureRenderer.Submit submit,
		RenderType baseType,
		@Nullable RenderType glintType,
		ModelGeometry geometry,
		int uniformColor,
		boolean hasFoil,
		@Nullable CachedItemQuadList spriteSource,
		BatchResolver batchResolver,
		SinglePoseWriter poseWriter
	) {
		ModelInstancing.Plan plan = currentPlan;
		ModelInstancing.Cycle cycle = currentCycle;
		if (plan == null || cycle == null) {
			return false;
		}
		int texels = geometry.instanceTexels();
		int neededTexels = hasFoil ? texels * 2 : texels;
		long bytes = (long) texels * InstanceRecordLayout.TEXEL_BYTES;
		ModelInstancing.Batch baseBatch = null;
		ModelInstancing.Batch glintBatch = null;
		long baseAddr = 0L;
		long glintAddr = 0L;
		try {
			baseBatch = batchResolver.resolve(plan, cycle, baseType, geometry);
			glintBatch = hasFoil ? batchResolver.resolve(plan, cycle, glintType, geometry) : null;
			baseAddr = baseBatch.data.reserve(bytes);
			long baseOffset = baseAddr - baseBatch.data.address();
			poseWriter.write(submit.pose(), baseAddr, uniformColor, submit.lightCoords(), submit.overlayCoords());
			if (glintBatch != null) {
				glintAddr = glintBatch.data.reserve(bytes);
				// Re-resolve base address after glint reserve (different batches, but defensive).
				MemoryUtil.memCopy(baseBatch.data.address() + baseOffset, glintAddr, bytes);
			}
		} catch (Throwable t) {
			if (glintBatch != null) {
				if (glintAddr != 0L) {
					glintBatch.data.unreserve(bytes);
				}
				if (glintBatch.instances == 0) {
					plan.batches.remove(glintBatch);
				}
			}
			if (baseBatch != null) {
				if (baseAddr != 0L) {
					baseBatch.data.unreserve(bytes);
				}
				if (baseBatch.instances == 0) {
					int idx = plan.batches.indexOf(baseBatch);
					if (idx >= 0) {
						if (idx < plan.surfaces) plan.surfaces--;
						plan.batches.remove(idx);
					}
				}
			}
			// Stop capturing further submits in this group, while preserving CAPTURED identities
			// until endGroup() so previously captured enchanted items never emit duplicate CPU foil.
			currentPlan = null;
			currentCycle = null;
			InstancingPolicy.disableModels("item pose capture failed", t);
			return false;
		}
		if (spriteSource != null) {
			spriteSource.stampAllSprites();
		}
		baseBatch.instances++;
		if (glintBatch != null) {
			glintBatch.instances++;
			CAPTURED.add(submit);
		}
		cycle.addTexels(neededTexels);
		if (!loggedActive) {
			loggedActive = true;
			LOGGER.info("GPU-instanced held items active on {} (first item {} quads, foil={})",
				InstancedGpu.backendName(), geometry.quadCount(), hasFoil);
		}
		return true;
	}

	/**
	 * True when {@code submit}'s {@code STANDARD} foil was already GPU-instanced with its base.
	 * Preserves identities for the rest of the group even if a later item capture fails and clears
	 * {@link #currentPlan}, preventing double GPU+CPU foil emission.
	 */
	public static boolean wasCapturedForFoil(ItemFeatureRenderer.Submit submit) {
		return !CAPTURED.isEmpty() && CAPTURED.contains(submit);
	}

	private static int layerColor(int[] tintLayers, int tintIndex) {
		if (tintIndex < 0 || tintIndex >= tintLayers.length) {
			return -1;
		}
		return tintLayers[tintIndex];
	}
}
