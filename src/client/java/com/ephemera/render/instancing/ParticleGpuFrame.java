package com.ephemera.render.instancing;

import java.util.ArrayList;
import java.util.Arrays;
import net.minecraft.client.particle.SingleQuadParticle;
import org.jspecify.annotations.Nullable;

/**
 * This frame's visible snapshot particles, as contiguous runs of record indices.
 *
 * <p>Extraction appends one run per particle render state and layer, in the order vanilla would
 * have written those particles into the layer's vertex draw. Only capped frames upload
 * {@link #visible()}. The GPU reads uncapped layers directly and draws each run as one instanced quad draw. Render thread only.
 */
public final class ParticleGpuFrame {
	public static final class Run {
		public @Nullable ParticleGpuSnapshot snapshot;
		public SingleQuadParticle.@Nullable Layer layer;
		public int start;
		public int count;
		/** Direct runs address the layer-ordered snapshot without a frame index buffer. */
		public boolean direct;
		public float forwardX, forwardY, forwardZ, farDepth;
		/** {@code anchor - camera} and the partial tick the CPU path would have used. */
		public float offsetX, offsetY, offsetZ, partialTick;
		/** Camera rotation quaternion of the extraction. */
		public float qx, qy, qz, qw;
		/** Byte offset of this run's info record in the uploaded info buffer. */
		public long infoOffset;

		void clear() {
			snapshot = null;
			layer = null;
			start = 0;
			count = 0;
			infoOffset = 0L;
		}
	}

	private static int[] visible = new int[4096];
	private static int visibleCount;
	private static final ArrayList<Run> RUNS = new ArrayList<>();
	private static int runCount;
	private static long frame;
	/** GPU upload state, owned by {@code InstancedGpu}. */
	public static @Nullable Object gpu;
	public static boolean uploaded;
	private static volatile boolean drawHookPresent;

	private ParticleGpuFrame() {}

	/** Called from the version's draw mixin as it loads; snapshots stay off without it. */
	public static boolean markDrawHookPresent() {
		drawHookPresent = true;
		return true;
	}

	public static boolean drawHookPresent() {
		return drawHookPresent;
	}

	/** Extraction start; the previous frame's runs have been drawn by now. */
	public static void beginFrame() {
		for (int i = 0; i < runCount; i++) {
			RUNS.get(i).clear();
		}
		runCount = 0;
		visibleCount = 0;
		uploaded = false;
		frame++;
	}

	/** World unload: drops all references to snapshots and trims oversized scratch storage. */
	public static void clear() {
		for (int i = 0; i < RUNS.size(); i++) {
			RUNS.get(i).clear();
		}
		RUNS.clear();
		runCount = 0;
		visibleCount = 0;
		if (gpu == null) {
			uploaded = false;
		}
		if (visible.length > 16384) {
			visible = new int[4096];
		}
	}

	public static long frame() {
		return frame;
	}

	/** Copies {@code count} record indices into a new run. */
	public static Run addRun(ParticleGpuSnapshot snapshot, SingleQuadParticle.Layer layer, int[] indices, int count) {
		if (visibleCount + count > visible.length) {
			visible = Arrays.copyOf(visible, Math.max(visible.length * 2, visibleCount + count));
		}
		System.arraycopy(indices, 0, visible, visibleCount, count);
		Run run = add(snapshot, layer, visibleCount, count, false);
		visibleCount += count;
		return run;
	}

	public static Run addLayer(ParticleGpuSnapshot snapshot, int slot) {
		return add(snapshot, snapshot.layers[slot], snapshot.layerStart[slot], snapshot.layerSize[slot], true);
	}

	private static Run add(ParticleGpuSnapshot snapshot, SingleQuadParticle.Layer layer, int start, int count, boolean direct) {
		Run run;
		if (runCount < RUNS.size()) {
			run = RUNS.get(runCount);
		} else {
			run = new Run();
			RUNS.add(run);
		}
		runCount++;
		run.snapshot = snapshot;
		run.layer = layer;
		run.direct = direct;
		run.start = start;
		run.count = count;
		return run;
	}

	public static int[] visible() {
		return visible;
	}

	public static int visibleCount() {
		return visibleCount;
	}

	public static int runCount() {
		return runCount;
	}

	public static Run run(int i) {
		return RUNS.get(i);
	}
}
