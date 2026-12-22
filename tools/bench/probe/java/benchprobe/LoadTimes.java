package benchprobe;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;

/**
 * Startup and loading times, in milliseconds. Start, title and join are always recorded.
 * {@code -Dephemera.bench.loading=true} replaces the scenes with: wait for every chunk of the join,
 * rebuild all sections, reload all resources, quit.
 */
public final class LoadTimes {
	public static final boolean ENABLED = Boolean.getBoolean("ephemera.bench.loading");
	private static final long JVM_START_MS = ManagementFactory.getRuntimeMXBean().getStartTime();
	private static final long QUIET_NS = 3_000_000_000L;
	private static final Map<String, Object> TIMES = new LinkedHashMap<>();

	private static final List<long[]> TIMELINE = new ArrayList<>();

	private static long sampleNs, joinNs, worldFrameNs, changeNs, stepNs, stepCpuNs;
	private static int chunks, step;
	private static boolean rendered;
	private static CompletableFuture<?> reload;

	private LoadTimes() {}

	/** After every rendered frame. */
	static void frame() {
		if (worldFrameNs != 0L && !ENABLED || step == 4) return;
		Minecraft mc = Minecraft.getInstance();
		long now = System.nanoTime();
		if (TIMES.isEmpty()) TIMES.put("bootstrap", net.minecraft.server.Bootstrap.bootstrapDuration.get());
		mark("firstFrame", !TIMES.containsKey("firstFrame"));
		mark("title", mc.gui.overlay() == null);
		if (mc.level == null || mc.player == null) return;
		if (joinNs == 0L) {
			joinNs = now;
			mark("levelCreated", true);
		}
		if (worldFrameNs == 0L) {
			if (mc.gui.screen() != null) return;
			worldFrameNs = changeNs = now;
			mark("firstWorldFrame", true);
			TIMES.put("joinToWorldFrame", ms(joinNs, now));
			return;
		}
		int loaded = mc.level.getChunkSource().getLoadedChunksCount();
		if (step == 0 && now - sampleNs > 50_000_000L) sample(mc, now, loaded);
		boolean all = mc.levelRenderer.hasRenderedAllSections();
		if (loaded != chunks || all != rendered) {
			chunks = loaded;
			rendered = all;
			changeNs = now;
		}
		boolean quiet = rendered && now - changeNs > QUIET_NS;
		if (step == 0 && quiet) {
			TIMES.put("worldFrameToAllChunks", ms(worldFrameNs, changeNs));
			TIMES.put("chunks", chunks);
			TIMES.put("timeline", TIMELINE);
			next(now);
			mc.levelExtractor.allChanged();
			rendered = false;
		} else if (step == 1 && quiet) {
			TIMES.put("rebuildAll", ms(stepNs, changeNs));
			next(now);
			reload = mc.reloadResourcePacks();
		} else if (step == 2 && reload.isDone()) {
			TIMES.put("reloadResources", ms(stepNs, now));
			TIMES.put("reloadCpu", (cpuNs() - stepCpuNs) / 1_000_000L);
			next(now);
			changeNs = now;
			rendered = false;
		} else if (step == 3 && quiet) {
			TIMES.put("reloadToAllChunks", ms(stepNs, changeNs));
			step = 4;
		}
	}

	/** Where chunks are during the join: on the server, on the client, waiting for a mesh. */
	private static void sample(Minecraft mc, long now, int loaded) {
		sampleNs = now;
		var server = mc.getSingleplayerServer();
		var level = server == null ? null : server.getLevel(mc.level.dimension());
		TIMELINE.add(new long[] {ms(worldFrameNs, now), level == null ? 0 : level.getChunkSource().getLoadedChunksCount(),
			level == null ? 0 : server.getTickCount(), loaded, mc.levelRenderer.sectionRenderDispatcher().getCompileQueueSize(),
			mc.levelRenderer.visibleSections().size(), cpuNs() / 1_000_000L});
	}

	static boolean done() {
		return step == 4;
	}

	static Map<String, Object> report() {
		return TIMES;
	}

	private static void next(long now) {
		step++;
		stepNs = now;
		stepCpuNs = cpuNs();
	}

	/** Milliseconds since the process started, and the processor time spent until then. */
	private static void mark(String name, boolean reached) {
		if (!reached || TIMES.containsKey(name)) return;
		TIMES.put(name, System.currentTimeMillis() - JVM_START_MS);
		TIMES.put(name + "Cpu", cpuNs() / 1_000_000L);
	}

	private static long ms(long from, long to) {
		return (to - from) / 1_000_000L;
	}

	private static long cpuNs() {
		return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
	}
}
