package benchprobe;

import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuQueryPool;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * GPU time per render pass ({@code -Dephemera.bench.gpuPasses=true}). Samples one frame in 16 with a
 * timestamp around each pass. The stamps wait for all earlier work, so the passes cannot overlap and
 * their sum is an upper bound on the frame's GPU time. Not for frame-rate runs.
 */
public final class GpuPassTimer {
	public static final boolean ENABLED = Boolean.getBoolean("ephemera.bench.gpuPasses") || Boolean.getBoolean("ephemera.bench.gpuFrameOnly");
	private static final boolean FRAME_ONLY = Boolean.getBoolean("ephemera.bench.gpuFrameOnly");
	private static final int EVERY = 16, RING = 8, MAX = 512;

	private static final class Frame {
		GpuQueryPool pool;
		final List<String> names = new ArrayList<>();
	}

	private static final Frame[] FRAMES = new Frame[RING];
	private static final Map<String, long[]> TOTALS = new HashMap<>();
	private static Frame current;
	private static int frame, slot, sampled;
	private static boolean stamping;

	private GpuPassTimer() {}

	/** Marks the end of whatever ran since the previous stamp and books it under {@code name}. */
	public static void stamp(CommandEncoder encoder, String name) {
		if (!ENABLED || FRAME_ONLY || current == null || stamping || current.names.size() >= MAX) return;
		writeStamp(encoder, name);
	}

	/** Marks the unserialized end of frame GPU work when {@code -Dephemera.bench.gpuFrameOnly=true}. */
	public static void endFrame() {
		if (!FRAME_ONLY || current == null || stamping) return;
		writeStamp(RenderSystem.getDevice().createCommandEncoder(), "frame");
	}

	private static void writeStamp(CommandEncoder encoder, String name) {
		if (current == null || stamping || current.names.size() >= MAX) return;
		stamping = true;
		try {
			encoder.writeTimestamp(current.pool, current.names.size());
			current.names.add(name);
		} finally {
			stamping = false;
		}
	}

	/** Frame boundary, before any of the next frame's GPU work. */
	public static void nextFrame() {
		if (!ENABLED) return;
		current = null;
		if (++frame % EVERY != 0) return;
		Frame next = FRAMES[slot];
		if (next == null) {
			FRAMES[slot] = next = new Frame();
			next.pool = RenderSystem.getDevice().createTimestampQueryPool(MAX);
		} else {
			read(next);
		}
		slot = (slot + 1) % RING;
		next.names.clear();
		current = next;
		writeStamp(RenderSystem.getDevice().createCommandEncoder(), "start");
	}

	private static void read(Frame f) {
		double ns = RenderSystem.getDevice().getDeviceInfo().timestampPeriod();
		long previous = 0L, first = 0L;
		for (int i = 0; i < f.names.size(); i++) {
			OptionalLong value = f.pool.getValue(i);
			if (value.isEmpty()) return;
			if (i == 0) {
				first = previous = value.getAsLong();
				continue;
			}
			long[] total = TOTALS.computeIfAbsent(f.names.get(i), k -> new long[2]);
			total[0] += (long) ((value.getAsLong() - previous) * ns);
			total[1]++;
			previous = value.getAsLong();
		}
		long[] whole = TOTALS.computeIfAbsent("TOTAL", k -> new long[2]);
		whole[0] += (long) ((previous - first) * ns);
		whole[1]++;
		sampled++;
	}

	public static void reset() {
		TOTALS.clear();
		sampled = 0;
	}

	/** Microseconds per frame, largest first. */
	public static Map<String, Object> report() {
		Map<String, Object> out = new LinkedHashMap<>();
		int n = Math.max(1, sampled);
		TOTALS.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]))
			.forEach(e -> out.put(e.getKey(), Math.round(e.getValue()[0] / 10.0 / n) / 100.0));
		return out;
	}
}
