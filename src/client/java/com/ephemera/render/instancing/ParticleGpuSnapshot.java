package com.ephemera.render.instancing;

import com.ephemera.core.render.ParticleSnapshotLayout;
import com.ephemera.core.render.ParticleSnapshotState;
import java.util.ArrayList;
import java.util.Arrays;
import net.minecraft.client.particle.SingleQuadParticle;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * Tick snapshot of one {@code QuadParticleGroup}.
 *
 * <p>Holds the group's particles in queue order as an {@link #order} sequence of GPU records and
 * CPU particles, so culling, per-sheet caps and the relative order of CPU-only particles stay
 * exactly as the per-particle path had them. GPU records are kept twice: as doubles for CPU culling
 * (the same interpolation the CPU path uses) and as anchor-relative floats for the GPU
 * ({@link ParticleSnapshotLayout}). Render thread only.
 */
public final class ParticleGpuSnapshot {
	private static long revision = 1L;
	private static long generation = 1L;
	private static final ArrayList<ParticleGpuSnapshot> LIVE = new ArrayList<>();

	public final ParticleSnapshotState state = new ParticleSnapshotState();
	private final InstanceStaging records = new InstanceStaging();
	private int recordCount;
	private long version;
	/** GPU slot holding the uploaded records, owned by {@code InstancedGpu}. */
	public @Nullable Object gpu;
	public long gpuVersion;
	private boolean registered;

	public double anchorX, anchorY, anchorZ;
	public int queueSize;
	/** {@code DynamicLightTracker.epoch()} the records were classified against. */
	public long dynamicLightEpoch;
	/** The draw distance its particles were chosen by. */
	public double maxDistanceSq;

	// GPU records, structure of arrays for culling.
	public double[] xo = new double[0], yo = xo, zo = xo, x = xo, y = xo, z = xo;
	public float[] size = new float[0];
	/** Per-frame shader terms: bit 0 flame size curve, bit 1 flame light emission. */
	public int[] kind = new int[0], age = kind, lifetime = kind;
	public int[] recordLayer = new int[0];
	public SingleQuadParticle[] owner = new SingleQuadParticle[0];

	/** Queue order: {@code >= 0} is a GPU record, {@code < 0} is CPU particle {@code -1 - value}. */
	public int[] order = new int[0];
	public int orderCount;
	public SingleQuadParticle[] cpu = new SingleQuadParticle[0];
	public int cpuCount;

	/** Layers seen by this snapshot; GPU records index into it. */
	public SingleQuadParticle.Layer[] layers = new SingleQuadParticle.Layer[8];
	public int layerCount;
	/** Per-frame visible records per layer, flushed into {@link ParticleGpuFrame} runs. */
	public int[][] layerVisible = new int[8][];
	public int[] layerVisibleCount = new int[8];
	private boolean[] layerGpu = new boolean[8];
	// Stable counting sort. The CPU arrays and order[] stay in queue order for capped frames.
	public int[] layerStart = new int[8], layerSize = new int[8];
	public int[] firstGpuLayer = new int[8], cpuBeforeLayer = new int[8];
	public int gpuLayerCount;
	private int[] gpuIndex = new int[0], sourceIndex = new int[0];

	/** Bumped at {@code ParticleEngine.tick} RETURN, after emitters and queued particles. */
	public static void onTick() {
		revision++;
	}

	public static long revision() {
		return revision;
	}

	public static long generation() {
		return generation;
	}

	/** Light, terrain or level changed: every snapshot rebuilds on its next frame. */
	public static void invalidateLight() {
		generation++;
	}

	/** World change or reload: rebuild everything and release every snapshot buffer. */
	public static void invalidateAll() {
		generation++;
		revision++;
		for (int i = 0; i < LIVE.size(); i++) {
			ParticleGpuSnapshot snapshot = LIVE.get(i);
			snapshot.state.invalidate();
			snapshot.registered = false;
			snapshot.records.free();
			snapshot.recordCount = 0;
			snapshot.orderCount = 0;
			snapshot.cpuCount = 0;
			Arrays.fill(snapshot.owner, null);
			Arrays.fill(snapshot.cpu, null);
			Arrays.fill(snapshot.layers, 0, snapshot.layerCount, null);
			snapshot.layerCount = 0;
			snapshot.gpuLayerCount = 0;
			InstancedGpu.releaseSnapshot(snapshot);
		}
		LIVE.clear();
	}

	public long version() {
		return version;
	}

	public int recordCount() {
		return recordCount;
	}

	public int sourceIndex(int gpuRecord) {
		return gpuLayerCount <= 1 ? gpuRecord : sourceIndex[gpuRecord];
	}

	public long recordAddress() {
		return records.address();
	}

	/** Starts a build anchored at the whole block containing the camera. */
	public void beginBuild(double cameraX, double cameraY, double cameraZ, int queueSize) {
		if (!registered) {
			registered = true;
			LIVE.add(this);
		}
		anchorX = ParticleSnapshotLayout.anchor(cameraX);
		anchorY = ParticleSnapshotLayout.anchor(cameraY);
		anchorZ = ParticleSnapshotLayout.anchor(cameraZ);
		this.queueSize = queueSize;
		records.reset();
		// A short burst can leave large backing arrays. Only the previous live prefix holds references.
		Arrays.fill(cpu, 0, cpuCount, null);
		Arrays.fill(owner, 0, recordCount, null);
		recordCount = 0;
		orderCount = 0;
		cpuCount = 0;
		for (int i = 0; i < layerCount; i++) {
			layers[i] = null;
		}
		layerCount = 0;
		gpuLayerCount = 0;
		if (order.length < queueSize) {
			order = new int[Math.max(queueSize, order.length * 2)];
		}
	}

	public void finishBuild() {
		// With one GPU layer the upload is already in queue order, even with CPU entries
		// in between. Its slot may have a stale nonzero offset from a mixed build.
		if (gpuLayerCount <= 1) {
			if (gpuLayerCount == 1) layerStart[firstGpuLayer[0]] = 0;
			version++;
			return;
		}
		if (gpuIndex.length < recordCount) {
			int capacity = Math.max(recordCount, Math.max(64, gpuIndex.length * 2));
			sourceIndex = new int[capacity];
			gpuIndex = new int[capacity];
		}
		int start = 0;
		for (int slot = 0; slot < layerCount; slot++) {
			layerStart[slot] = start;
			start += layerSize[slot];
			layerSize[slot] = 0;
		}
		for (int i = 0; i < recordCount; i++) {
			int slot = recordLayer[i];
			int dst = layerStart[slot] + layerSize[slot]++;
			gpuIndex[i] = dst;
			sourceIndex[dst] = i;
		}
		version++;
	}

	/** Write contiguous layer runs directly into the mapped buffer, once per snapshot. */
	public void uploadRecords(long dst) {
		long src = records.address();
		int stride = ParticleSnapshotLayout.RECORD_BYTES;
		if (gpuLayerCount <= 1) {
			MemoryUtil.memCopy(src, dst, (long) recordCount * stride);
			return;
		}
		for (int i = 0; i < recordCount; i++) {
			MemoryUtil.memCopy(src + (long) sourceIndex[i] * stride, dst + (long) i * stride, stride);
		}
	}

	/** Abandons the current build, so the next frame builds again. */
	public void abandonBuild() {
		state.invalidate();
		Arrays.fill(owner, 0, recordCount, null);
		recordCount = 0;
		orderCount = 0;
		Arrays.fill(cpu, 0, cpuCount, null);
		cpuCount = 0;
		version++;
	}

	public int layerSlot(SingleQuadParticle.Layer layer) {
		for (int i = 0; i < layerCount; i++) {
			if (layers[i] == layer) {
				return i;
			}
		}
		if (layerCount == layers.length) {
			layers = Arrays.copyOf(layers, layerCount * 2);
			layerVisible = Arrays.copyOf(layerVisible, layerCount * 2);
			layerVisibleCount = Arrays.copyOf(layerVisibleCount, layerCount * 2);
			layerStart = Arrays.copyOf(layerStart, layers.length);
			layerSize = Arrays.copyOf(layerSize, layers.length);
			firstGpuLayer = Arrays.copyOf(firstGpuLayer, layers.length);
			cpuBeforeLayer = Arrays.copyOf(cpuBeforeLayer, layers.length);
		}
		layers[layerCount] = layer;
		layerVisibleCount[layerCount] = 0;
		layerSize[layerCount] = 0;
		return layerCount++;
	}

	/** Scratch flags, one per layer seen so far: may that layer use the GPU this build. */
	public boolean[] beginLayerFlags() {
		if (layerGpu.length < layerCount) {
			layerGpu = new boolean[layers.length];
		}
		Arrays.fill(layerGpu, false);
		return layerGpu;
	}

	public void addCpu(SingleQuadParticle particle) {
		if (cpuCount == cpu.length) {
			cpu = Arrays.copyOf(cpu, Math.max(64, cpuCount * 2));
		}
		order[orderCount++] = -1 - cpuCount;
		cpu[cpuCount++] = particle;
	}

	/**
	 * Appends a GPU record and returns its index. Positions are the particle's previous and current
	 * coordinates; {@code color} is ARGB and {@code light} the packed lightmap coordinates.
	 * {@code kind} selects the per-frame flame terms, which read {@code age} and {@code lifetime}.
	 */
	public int addRecord(SingleQuadParticle particle, int layerSlot, double xo, double yo, double zo, double x, double y, double z,
			float oRoll, float roll, float quadSize, float u0, float u1, float v0, float v1, int color, int light,
			int kind, int age, int lifetime) {
		int r = recordCount;
		if (r == this.xo.length) {
			int n = Math.max(64, r * 2);
			this.xo = Arrays.copyOf(this.xo, n);
			this.yo = Arrays.copyOf(this.yo, n);
			this.zo = Arrays.copyOf(this.zo, n);
			this.x = Arrays.copyOf(this.x, n);
			this.y = Arrays.copyOf(this.y, n);
			this.z = Arrays.copyOf(this.z, n);
			this.size = Arrays.copyOf(this.size, n);
			this.kind = Arrays.copyOf(this.kind, n);
			this.age = Arrays.copyOf(this.age, n);
			this.lifetime = Arrays.copyOf(this.lifetime, n);
			this.recordLayer = Arrays.copyOf(this.recordLayer, n);
			this.owner = Arrays.copyOf(this.owner, n);
		}
		this.xo[r] = xo;
		this.yo[r] = yo;
		this.zo[r] = zo;
		this.x[r] = x;
		this.y[r] = y;
		this.z[r] = z;
		this.size[r] = quadSize;
		this.kind[r] = kind;
		this.age[r] = age;
		this.lifetime[r] = lifetime;
		this.recordLayer[r] = layerSlot;
		if (layerSize[layerSlot]++ == 0) {
			firstGpuLayer[gpuLayerCount] = layerSlot;
			cpuBeforeLayer[gpuLayerCount++] = cpuCount;
		}
		long a = records.reserve(ParticleSnapshotLayout.RECORD_BYTES);
		MemoryUtil.memPutFloat(a, ParticleSnapshotLayout.relative(xo, anchorX));
		MemoryUtil.memPutFloat(a + 4, ParticleSnapshotLayout.relative(yo, anchorY));
		MemoryUtil.memPutFloat(a + 8, ParticleSnapshotLayout.relative(zo, anchorZ));
		MemoryUtil.memPutFloat(a + 12, oRoll);
		MemoryUtil.memPutFloat(a + 16, ParticleSnapshotLayout.relative(x, anchorX));
		MemoryUtil.memPutFloat(a + 20, ParticleSnapshotLayout.relative(y, anchorY));
		MemoryUtil.memPutFloat(a + 24, ParticleSnapshotLayout.relative(z, anchorZ));
		MemoryUtil.memPutFloat(a + 28, roll);
		MemoryUtil.memPutFloat(a + 32, u0);
		MemoryUtil.memPutFloat(a + 36, u1);
		MemoryUtil.memPutFloat(a + 40, v0);
		MemoryUtil.memPutFloat(a + 44, v1);
		MemoryUtil.memPutInt(a + 48, color);
		MemoryUtil.memPutInt(a + 52, light);
		MemoryUtil.memPutFloat(a + 56, quadSize);
		MemoryUtil.memPutInt(a + 60, kind == 0 ? 0 : ParticleSnapshotLayout.packTerms(kind, age, lifetime));
		this.owner[r] = particle;
		recordCount = r + 1;
		order[orderCount++] = r;
		return r;
	}

	/** Clears every layer's per-frame visible list. */
	public void beginFrameLists() {
		for (int i = 0; i < layerCount; i++) {
			layerVisibleCount[i] = 0;
		}
	}

	public void markVisible(int record) {
		int slot = recordLayer[record];
		int[] list = layerVisible[slot];
		int n = layerVisibleCount[slot];
		if (list == null || n == list.length) {
			list = list == null ? new int[256] : Arrays.copyOf(list, n * 2);
			layerVisible[slot] = list;
		}
		list[n] = gpuLayerCount <= 1 ? record : gpuIndex[record];
		layerVisibleCount[slot] = n + 1;
	}
}
