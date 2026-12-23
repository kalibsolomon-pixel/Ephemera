package com.ephemera.visuals;

import com.ephemera.core.diagnostics.FrameRecorder;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.GpuQueryPool;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.lwjgl.opengl.GL33C;

/**
 * Times the graphics card while a recording runs, on Vulkan and OpenGL. It notes the time when the card
 * reaches the start of a frame, each of a few sections and the end. One frame in four is timed, because the
 * notes hold the card up a little.
 */
final class GpuClock {
	private static final int SLOTS = 6, NOTES = 24, EVERY = 4;
	/** Sections that draw. Anything else counts as "other". */
	static final Set<String> SECTIONS = Set.of("prepareFeatures", "executeFrameGraph", "solidTerrain", "renderSolidFeatures",
		"renderTranslucentFeatures", "translucentTerrain", "uploadTerrainBuffers", "hand", "screenEffects", "gui", "present", "swapchainBlit");
	/** Marked right before the frame is given to the driver. */
	static final Set<String> HANDED_OVER = Set.of("swapBuffers", "submit");

	private final GpuQueryPool[] queries = new GpuQueryPool[SLOTS];
	private final String[][] labels = new String[SLOTS][NOTES];
	private final int[] notes = new int[SLOTS];
	private final long[] submitted = new long[SLOTS];
	private final Map<String, long[]> times = new LinkedHashMap<>();
	private final FrameRecorder recorder;
	private final double tickNs;
	/** Vulkan's clock cannot be compared with Java's. */
	private final boolean openGl;
	private CommandEncoder encoder;
	private int frame, next, oldest, sampled;
	private boolean open;
	/** The card's clock minus Java's. */
	private long offset, offsetAt;

	GpuClock(FrameRecorder recorder) {
		this.recorder = recorder;
		GpuDevice device = RenderSystem.getDevice();
		openGl = !device.getDeviceInfo().backendName().equals("Vulkan");
		tickNs = device.getDeviceInfo().timestampPeriod();
		if (tickNs > 0) for (int i = 0; i < SLOTS; i++) queries[i] = device.createTimestampQueryPool(NOTES);
	}

	void begin(long now) {
		open = false;
		if (tickNs <= 0) return;
		while (oldest != next && collect(oldest)) oldest = (oldest + 1) % SLOTS;
		if (frame++ % EVERY != 0 || (next + 1) % SLOTS == oldest) return;
		if (openGl && (offsetAt == 0L || now - offsetAt > 20_000_000_000L)) {
			offset = GL33C.glGetInteger64(GL33C.GL_TIMESTAMP) - System.nanoTime();
			offsetAt = now;
		}
		encoder = RenderSystem.getDevice().createCommandEncoder();
		open = true;
		notes[next] = 0;
		note("other");
	}

	void section(String name) {
		if (open && SECTIONS.contains(name)) note(name);
	}

	/** A timed section is over and {@code outer}, or null, is what it was in. */
	void sectionEnds(String name, String outer) {
		if (open && SECTIONS.contains(name)) note(outer != null && SECTIONS.contains(outer) ? outer : "other");
	}

	/** Everything for this frame has been handed to the card. */
	void end() {
		if (!open) return;
		open = false;
		int count = Math.min(notes[next], NOTES - 1);
		notes[next] = count + 1;
		encoder.writeTimestamp(queries[next], count);
		submitted[next] = System.nanoTime();
		next = (next + 1) % SLOTS;
	}

	private void note(String label) {
		int count = notes[next];
		if (count >= NOTES - 1) return;
		encoder.writeTimestamp(queries[next], count);
		labels[next][count] = label;
		notes[next] = count + 1;
	}

	private boolean collect(int slot) {
		int last = notes[slot] - 1;
		if (queries[slot].getValue(last).isEmpty()) return false;
		OptionalLong[] values = queries[slot].getValues(0, last + 1);
		for (OptionalLong value : values) if (value.isEmpty()) return false;
		for (int i = 0; i < last; i++) {
			times.computeIfAbsent(labels[slot][i], name -> new long[1])[0] += Math.max(0L, ns(values[i + 1].getAsLong() - values[i].getAsLong()));
		}
		long end = values[last].getAsLong(), busy = ns(end - values[0].getAsLong());
		if (busy > 0L) {
			sampled++;
			recorder.gpu(busy, openGl ? Math.max(0L, end - offset - submitted[slot]) : -1L);
		}
		return true;
	}

	private long ns(long ticks) {
		return Math.round(ticks * tickNs);
	}

	void close() {
		open = false;
		for (GpuQueryPool pool : queries) if (pool != null) pool.close();
	}

	void report(StringBuilder out) {
		if (sampled == 0) return;
		out.append("\n== Graphics card, ms per frame").append(openGl ? ". While it waits for the processor, the waiting counts too" : "").append(" ==\n");
		times.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]))
			.forEach(e -> out.append(String.format(java.util.Locale.ROOT, "%8.2f  %s%n", e.getValue()[0] / 1e6 / sampled, e.getKey())));
	}
}
