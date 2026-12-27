package com.ephemera.visuals;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.FrameRecorder;
import com.ephemera.core.diagnostics.MixinHealth;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.network.chat.Component;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.util.profiling.metrics.MetricCategory;

/**
 * Records what each frame spends its time on while the player plays, and writes it to a text file they can
 * send. It listens to the section marks of the game's own profiler. Does nothing until started.
 */
public final class PerformanceRecorder implements ProfilerFiller {
	private static final SystemToast.SystemToastId TOAST = new SystemToast.SystemToastId(8000L);
	private static final long LONGEST_NS = 600_000_000_000L;
	private static PerformanceRecorder active;
	private static Component lastResult;

	public static String status() {
		if (active == null) return lastResult == null ? Component.translatable("ephemera.recording.off").getString() : lastResult.getString();
		int seconds = (int) active.recorder.seconds();
		return String.format(java.util.Locale.ROOT, "%d:%02d / 10:00", seconds / 60, seconds % 60);
	}

	private final Minecraft minecraft = Minecraft.getInstance();
	private final FrameRecorder recorder = new FrameRecorder();
	private final GpuClock gpu = new GpuClock(recorder);
	private final PcMonitor pc = new PcMonitor(Thread.currentThread());
	private final String[] open = new String[64];
	private final long markNs = markCost();
	private int depth;
	private boolean closing;
	/** Its last frame still goes on while the file is written. */
	private boolean done;

	private PerformanceRecorder() {
		pc.start();
	}

	public static boolean recording() {
		return active != null;
	}

	/** Starts a recording, or stops and saves the running one. Render thread. */
	public static void toggle() {
		if (active != null) {
			stop(false);
			return;
		}
		lastResult = null;
		active = new PerformanceRecorder();
		active.toast("ephemera.recording.started", Component.translatable("ephemera.recording.started.hint"));
	}

	public static Path folder() {
		return FabricLoader.getInstance().getGameDir().resolve("ephemera-recordings");
	}

	public static void openFolder() {
		folder().toFile().mkdirs();
		RecorderGame.open(folder());
	}

	/** At the start of every frame: the profiler for it. */
	public static ProfilerFiller decorate(ProfilerFiller profiler) {
		PerformanceRecorder recording = active;
		if (recording == null || !recording.begin()) return profiler;
		return profiler == InactiveProfiler.INSTANCE ? recording : ProfilerFiller.combine(profiler, recording);
	}

	/** Around work without a mark of its own. */
	public static void enter(String section) {
		if (active != null) active.push(section);
	}

	public static void exit() {
		if (active != null) active.pop();
	}

	/** Saves what there is. {@code quitting} waits for the file. */
	public static void stop(boolean quitting) {
		PerformanceRecorder done = active;
		if (done == null) return;
		active = null;
		done.done = true;
		done.pc.finish();
		done.gpu.close();
		if (done.recorder.frames() == 0) {
			lastResult = Component.translatable("ephemera.recording.empty");
			if (!quitting) done.toast("ephemera.recording.empty", Component.translatable("ephemera.recording.empty.hint"));
			return;
		}
		lastResult = Component.translatable("ephemera.recording.saving");
		String about = done.about();
		if (quitting) done.save(about);
		else Thread.ofPlatform().name("Ephemera recording").daemon().start(() -> {
			Path file = done.save(about);
			done.minecraft.execute(() -> {
				lastResult = file == null ? Component.translatable("ephemera.recording.failed.hint") : Component.literal(file.getFileName().toString());
				done.toast(file == null ? "ephemera.recording.failed" : "ephemera.recording.saved",
				lastResult);
			});
		});
	}

	private boolean begin() {
		boolean playing = minecraft.level != null && minecraft.player != null && !RecorderGame.menuOpen(minecraft)
			&& minecraft.isWindowActive() && !minecraft.isPaused();
		long now = System.nanoTime();
		if (recorder.frame(now, playing, PcMonitor.collections())) recorder.second(world() + pc.latest());
		depth = 0;
		closing = false;
		if (recorder.seconds() * 1e9f > LONGEST_NS) {
			stop(false);
			return false;
		}
		gpu.begin(now, playing);
		return playing;
	}

	private String world() {
		var builder = RecorderGame.chunkBuilder(minecraft);
		return String.format(java.util.Locale.ROOT, "%6d %8d %7d %7d", RecorderGame.chunks(minecraft), minecraft.level.getEntityCount(),
			builder == null ? 0 : builder.getCompileQueueSize(), builder == null ? 0 : builder.getFreeBufferCount());
	}

	@Override
	public void push(String name) {
		if (done) return;
		// The picture is complete once it is handed over.
		if (!closing && GpuClock.HANDED_OVER.contains(name)) {
			closing = true;
			gpu.end();
		}
		gpu.section(name);
		if (depth < open.length) open[depth] = name;
		depth++;
		recorder.enter(name, System.nanoTime());
	}

	@Override
	public void pop() {
		if (done) return;
		recorder.exit(System.nanoTime());
		if (depth > 0 && --depth < open.length) gpu.sectionEnds(open, depth);
	}

	/** A timed pass can contain untimed groups such as executeFrameGraph > main > solidTerrain. */
	static String timedParent(String[] stack, int depth) {
		while (depth > 0) {
			String name = stack[--depth];
			if (GpuClock.SECTIONS.contains(name)) return name;
		}
		return "other";
	}

	@Override public void popPush(String name) { pop(); push(name); }
	/** These name things like entity types. Making the names would cost more than they tell. */
	@Override public void push(Supplier<String> name) { push("(each)"); }
	@Override public void popPush(Supplier<String> name) { popPush("(each)"); }
	@Override public void startTick() {}
	@Override public void endTick() {}
	@Override public void markForCharting(MetricCategory category) {}
	@Override public void incrementCounter(String name, int amount) {}
	@Override public void incrementCounter(Supplier<String> name, int amount) {}

	private static long markCost() {
		FrameRecorder scratch = new FrameRecorder();
		long start = System.nanoTime();
		for (int i = 0; i < 20_000; i++) {
			scratch.enter("a", System.nanoTime());
			scratch.exit(System.nanoTime());
		}
		return (System.nanoTime() - start) / 20_000L;
	}

	private Path save(String about) {
		StringBuilder out = new StringBuilder(about);
		recorder.report(out, " chunks entities toBuild freeBuf" + PcMonitor.COLUMNS, minecraft.options.enableVsync().get());
		gpu.report(out);
		Path file = folder().resolve("recording-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss")) + ".txt");
		try {
			Files.createDirectories(folder());
			Files.writeString(file, out);
			EphemeraCommon.LOGGER.info("Saved a performance recording to {}", file.getFileName());
			return file;
		} catch (IOException e) {
			EphemeraCommon.LOGGER.warn("Could not save the performance recording", e);
			return null;
		}
	}

	private void toast(String title, Component text) {
		SystemToast.add(RecorderGame.toasts(minecraft), TOAST, Component.translatable(title), text);
	}

	/** The PC, the mods and the settings. Render thread. */
	private String about() {
		StringBuilder out = new StringBuilder("Ephemera performance recording. It holds no player names, chat, servers or positions.\n\n");
		var loader = FabricLoader.getInstance();
		Runtime java = Runtime.getRuntime();
		out.append("Graphics: ").append(RecorderGame.graphics()).append('\n');
		out.append("Screen: ").append(minecraft.getWindow().getWidth()).append('x').append(minecraft.getWindow().getHeight()).append(" at ")
			.append(RecorderGame.refreshRate(minecraft)).append(" Hz\n");
		out.append("PC: ").append(java.availableProcessors()).append(" processor threads, ").append(pc.memory()).append(" MB memory, ")
			.append(System.getProperty("os.name")).append(", power plan ").append(PcMonitor.powerPlan()).append('\n');
		out.append("Java ").append(System.getProperty("java.version")).append(", up to ").append(java.maxMemory() >> 20).append(" MB, ")
			.append(ManagementFactory.getGarbageCollectorMXBeans().stream().map(b -> b.getName()).collect(Collectors.joining(", "))).append('\n');
		// Only memory and VM switches: other arguments can hold paths and names.
		out.append("Java arguments: ").append(ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
			.filter(a -> a.matches("-X(m[sxn]|ss)\\w+|-XX:[+-]?\\w+(=\\w+)?")).collect(Collectors.joining(" "))).append('\n');
		out.append("Ephemera: ").append(MixinHealth.summary()).append(", stood down ").append(MixinHealth.stoodDown()).append(", failed ")
			.append(MixinHealth.failed().keySet()).append('\n');
		out.append("Ephemera settings that are not the default: ").append(changedSettings()).append('\n');
		out.append("Resource packs: ").append(minecraft.getResourcePackRepository().getSelectedIds().stream()
			.filter(id -> id.startsWith("file/")).collect(Collectors.joining(", "))).append('\n');
		out.append("Mods: ").append(loader.getAllMods().stream().filter(mod -> mod.getContainingMod().isEmpty())
			.map(mod -> mod.getMetadata().getId() + ' ' + mod.getMetadata().getVersion().getFriendlyString()).collect(Collectors.joining(", "))).append('\n');
		out.append("Options: ").append(options()).append('\n');
		out.append("Cost of recording: ").append(markNs).append(" ns per section\n\n");
		return out.toString();
	}

	private String options() {
		var o = minecraft.options;
		return "limit " + o.framerateLimit().get() + ", now " + minecraft.getFramerateLimitTracker().getFramerateLimit() + ", vsync " + o.enableVsync().get()
			+ ", when idle " + o.inactivityFpsLimit().get() + ", render distance " + o.getEffectiveRenderDistance() + " (set " + o.renderDistance().get()
			+ "), simulation " + o.simulationDistance().get() + ", entity distance " + o.entityDistanceScaling().get() + ", clouds " + o.cloudStatus().get()
			+ ", particles " + o.particles().get() + ", mipmaps " + o.mipmapLevels().get() + ", filtering " + o.textureFiltering().get()
			+ ", smooth lighting " + o.ambientOcclusion().get() + ", biome blend " + o.biomeBlendRadius().get() + ", entity shadows " + o.entityShadows().get()
			+ ", see-through leaves " + o.cutoutLeaves().get() + ", improved transparency " + o.improvedTransparency().get() + ", chunk priority "
			+ o.prioritizeChunkUpdates().get() + ", gui scale " + o.guiScale().get() + ", fullscreen " + o.fullscreen().get();
	}

	private static String changedSettings() {
		StringBuilder out = new StringBuilder();
		EphemeraConfig defaults = new EphemeraConfig();
		for (Field field : EphemeraConfig.class.getFields()) {
			if (Modifier.isStatic(field.getModifiers())) continue;
			try {
				Object value = field.get(EphemeraCommon.config());
				if (!Objects.deepEquals(value, field.get(defaults))) out.append(out.isEmpty() ? "" : ", ").append(field.getName()).append('=').append(value);
			} catch (IllegalAccessException e) {
				throw new IllegalStateException(e);
			}
		}
		return out.isEmpty() ? "none" : out.toString();
	}
}
