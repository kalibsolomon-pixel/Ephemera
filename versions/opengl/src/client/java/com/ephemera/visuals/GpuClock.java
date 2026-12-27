package com.ephemera.visuals;

import com.ephemera.core.diagnostics.FrameRecorder;
import java.util.LinkedHashMap;
import java.util.Map;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL33C;

/**
 * Times the graphics card while a recording runs. It notes the time when it reaches the start of a frame, each
 * of a few sections and the end. One frame in four is timed, because the notes hold the card up a little.
 */
final class GpuClock {
	private static final int SLOTS = 6, EVERY = 4;
	static final int NOTES = 48;
	/** Sections of the 1.21.11 and 26.1.2 renderer that draw. Anything else counts as "other". */
	static final java.util.Set<String> SECTIONS = java.util.Set.of("sky", "terrain", "renderFeatures", "renderSolidFeatures", "renderTranslucentFeatures", "submitEntities", "submitBlockEntities",
		"translucent", "string", "clouds", "weather", "particles", "hand", "screenEffects", "blur", "guiRendering", "gui", "blit", "present");

	/** Marked right before the frame is given to the driver. */
	static final java.util.Set<String> HANDED_OVER = java.util.Set.of("updateDisplay", "swapBuffers");

	private final int[][] queries = new int[SLOTS][NOTES];
	private final String[][] labels = new String[SLOTS][NOTES];
	private final int[] notes = new int[SLOTS];
	private final FrameRecorder.GpuSample[] samples = new FrameRecorder.GpuSample[SLOTS];
	private final Map<String, long[]> times = new LinkedHashMap<>();
	private final FrameRecorder recorder;
	private final boolean works = GL.getCapabilities().OpenGL33 || GL.getCapabilities().GL_ARB_timer_query;
	private int frame, next, oldest, sampled;
	private boolean open;
	/** The card's clock minus Java's. */
	private long offset, offsetAt;

	GpuClock(FrameRecorder recorder) {
		this.recorder = recorder;
		for (int i = 0; i < SLOTS; i++) samples[i] = new FrameRecorder.GpuSample();
		if (works) for (int[] slot : queries) GL15C.glGenQueries(slot);
	}

	void begin(long now, boolean playing) {
		open = false;
		if (!works) return;
		while (oldest != next && collect(oldest)) oldest = (oldest + 1) % SLOTS;
		if (!playing || frame++ % EVERY != 0 || (next + 1) % SLOTS == oldest) return;
		if (offsetAt == 0L || now - offsetAt > 20_000_000_000L) {
			offset = GL33C.glGetInteger64(GL33C.GL_TIMESTAMP) - System.nanoTime();
			offsetAt = now;
		}
		open = true;
		notes[next] = 0;
		note("other");
	}

	void section(String name) {
		if (open && SECTIONS.contains(name)) note(name);
	}

	void sectionEnds(String[] stack, int depth) {
		if (open && SECTIONS.contains(stack[depth])) note(PerformanceRecorder.timedParent(stack, depth));
	}

	/** Everything for this frame has been handed to the card. */
	void end() {
		if (!open) return;
		open = false;
		int count = Math.min(notes[next], NOTES - 1);
		notes[next] = count + 1;
		GL33C.glQueryCounter(queries[next][count], GL33C.GL_TIMESTAMP);
		recorder.submitGpu(samples[next], System.nanoTime());
		next = (next + 1) % SLOTS;
	}

	private void note(String label) {
		int count = notes[next];
		if (count >= NOTES - 1) {
			// Keep the end timestamp, but don't bill the rest of the frame to the last section.
			labels[next][NOTES - 2] = "unclassified tail";
			return;
		}
		GL33C.glQueryCounter(queries[next][count], GL33C.GL_TIMESTAMP);
		labels[next][count] = label;
		notes[next] = count + 1;
	}

	private boolean collect(int slot) {
		int last = notes[slot] - 1;
		if (GL15C.glGetQueryObjecti(queries[slot][last], GL15C.GL_QUERY_RESULT_AVAILABLE) == GL11C.GL_FALSE) return false;
		if (!samples[slot].counted()) return true;
		long first = 0L, before = 0L;
		for (int i = 0; i <= last; i++) {
			long at = GL33C.glGetQueryObjecti64(queries[slot][i], GL15C.GL_QUERY_RESULT);
			if (i == 0) first = at;
			else times.computeIfAbsent(labels[slot][i - 1], name -> new long[1])[0] += Math.max(0L, at - before);
			before = at;
		}
		if (before > first) {
			sampled++;
			recorder.gpu(samples[slot], before - first, Math.max(0L, before - offset - samples[slot].submitted()));
		}
		return true;
	}

	void close() {
		open = false;
		if (works) for (int[] slot : queries) GL15C.glDeleteQueries(slot);
	}

	void report(StringBuilder out) {
		if (sampled == 0) return;
		out.append("\n== Graphics card, ms per frame. While it waits for the processor, the waiting counts too ==\n");
		times.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]))
			.forEach(e -> out.append(String.format(java.util.Locale.ROOT, "%8.2f  %s%n", e.getValue()[0] / 1e6 / sampled, e.getKey())));
	}
}
