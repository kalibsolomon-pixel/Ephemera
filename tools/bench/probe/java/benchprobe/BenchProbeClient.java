package benchprobe;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.blaze3d.systems.RenderSystem;
import com.sun.management.ThreadMXBean;
import jdk.jfr.Recording;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.InactivityFpsLimit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.core.particles.ParticleTypes;
import benchprobe.mixin.AttackInvoker;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.phys.EntityHitResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Competitor-agnostic, near-zero-overhead multi-scenario benchmark probe.
 * Measures exact frame times, 1%/0.1% lows, render-thread allocations, GC pauses,
 * chunk rebuild burst latency, JFR CPU profiles, and captures reference screenshots.
 */
public final class BenchProbeClient implements ClientModInitializer {
	private static final Logger LOGGER = LoggerFactory.getLogger("EphemeraBenchProbe");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	private static final Path OUT_DIR = Path.of(System.getProperty("ephemera.bench.out", "build/bench/out"));
	private static final String LABEL = System.getProperty("ephemera.bench.label", "unknown");
	private static final String BACKEND = System.getProperty("ephemera.bench.backend", "OPENGL").toLowerCase();
	private static final boolean JFR_ENABLED = Boolean.parseBoolean(System.getProperty("ephemera.bench.jfr", "true"));
	private static final boolean JFR_ALLOC_ENABLED = Boolean.parseBoolean(System.getProperty("ephemera.bench.jfrAlloc", "false"));
	/** Writes every measured frame interval (ns, little-endian longs) next to the results. */
	private static final boolean RAW_FRAMES = Boolean.getBoolean("ephemera.bench.rawFrames");
	private static final boolean SPARK_ENABLED = Boolean.parseBoolean(System.getProperty("ephemera.bench.spark", "false"));
	private static final int DURATION_SEC = Integer.parseInt(System.getProperty("ephemera.bench.durationSec", "6"));
	private static final int VISTA_RD = Integer.parseInt(System.getProperty("ephemera.bench.rd", "20"));
	private static final String SUITE = System.getProperty("ephemera.bench.suite", "default").toLowerCase();
	private static final int FPS_CAP = Integer.parseInt(System.getProperty("ephemera.bench.fpsCap", "0"));
	private static final boolean VSYNC_ENABLED = Boolean.parseBoolean(System.getProperty("ephemera.bench.vsync", "false"));
	private static final boolean BORDERLESS_ENABLED = Boolean.parseBoolean(System.getProperty("ephemera.bench.borderless", "false"));
	private static final String SCENE1_NAME = "terrain_vista_rd" + VISTA_RD;
	private static final long PROBE_INIT_NS = System.nanoTime();
	private static final long PROBE_INIT_EPOCH_MS = System.currentTimeMillis();

	private enum Phase {
		WAIT_FOR_WORLD,
		INIT_WORLD,
		WARMUP,
		SCENE1_SETUP,
		SCENE1_SETTLE,
		SCENE1_MEASURE,
		SCENE2_SETUP,
		SCENE2_SETTLE,
		SCENE2_MEASURE,
		SCENE3_SETUP,
		SCENE3_MEASURE,
		SCENE4_SETUP,
		SCENE4_SETTLE,
		SCENE4_MEASURE,
		G1_MOUSE_SETUP,
		G1_MOUSE_SETTLE,
		G1_MOUSE_MEASURE,
		G2_FLUID_SETUP,
		G2_FLUID_SETTLE,
		G2_FLUID_MEASURE,
		G3_FLIGHT_SETUP,
		G3_FLIGHT_SETTLE,
		G3_FLIGHT_MEASURE,
		G4_WORLDGEN_SETUP,
		G4_WORLDGEN_SETTLE,
		G4_WORLDGEN_MEASURE,
		SERVER_SETUP,
		SERVER_SETTLE,
		SERVER_MEASURE,
		PVP_ARENA_SETUP,
		PVP_DUEL_SETUP,
		PVP_DUEL_SETTLE,
		PVP_DUEL_MEASURE,
		PVP_CROWD24_SETUP,
		PVP_CROWD24_SETTLE,
		PVP_CROWD24_MEASURE,
		PVP_CROWD48_SETUP,
		PVP_CROWD48_SETTLE,
		PVP_CROWD48_MEASURE,
		ATTACH_SETTLE,
		ATTACH_MEASURE,
		FINISH,
		DONE
	}

	private static Phase phase = Phase.WAIT_FOR_WORLD;
	private static long phaseStartNs = 0L;
	private static int phaseTicks = 0;

	// Pre-allocated frame timing buffers (handles up to 1,000,000 intervals + 1,000,001 render durations)
	private static final long[] FRAME_DELTAS = new long[1_000_000];
	private static final long[] RENDER_DURATIONS = new long[1_000_001];
	private static int frameCount = 0;
	private static int renderCount = 0;
	private static int truncatedFrames = 0;
	private static int truncatedRenderFrames = 0;
	private static long lastFrameNs = 0L;
	private static long currentRenderStartNs = 0L;
	private static boolean measuringFrames = false;
	/** Runs client ticks this often while measuring, to profile the tick itself. 0 leaves them alone. */
	private static final float TICK_MS = Float.parseFloat(System.getProperty("ephemera.bench.tickMs", "0"));
	private static boolean focusedAtStart = false;

	// Camera motion modes during frame measurement
	private static int motionMode = 0; // 0=none, 1=sweep, 2=flick, 3=flight, 4=frontier, 5=timed camera pan, 6=arena sway
	private static long sweepStartNs = 0L;
	private static final boolean FLIGHT = "flight".equals(SUITE);
	private static final boolean COMBAT = "combat".equals(SUITE);
	private static final boolean STRESS = FLIGHT || COMBAT;
	/** Multiplayer match: team-colored sidebar, live chat, holograms and armored player models. */
	private static final boolean MATCH = "server".equals(SUITE);
	/** Pool, stained glass and flowing water: every translucent terrain path, for compatibility checks. */
	private static final boolean WATER = "water".equals(SUITE);
	private static final boolean SERVER = MATCH || WATER;
	/** Deterministic moving armored PvP crowd suite: pvp_duel_2, pvp_crowd_24, pvp_crowd_48. */
	private static final boolean PVP_CROWD = "pvp_crowd".equals(SUITE);
	private static final Map<UUID, double[]> PVP_PREV_POS = new HashMap<>();
	private static final java.util.Set<UUID> PVP_MOVED_IDS = new java.util.HashSet<>();
	private static int pvpVisibleMax = 0;
	private static int pvpSimTick = 0;
	/** Joins whatever the launch arguments name and only watches: the player's own options, no commands. */
	private static final boolean ATTACH = "attach".equals(SUITE);
	private static final int ATTACH_SETTLE_SEC = Integer.getInteger("ephemera.bench.settleSec", 20);
	private static final String SERVER_SCENE = WATER ? "water" : "server_match";
	private static final boolean MOTION = "motion".equals(SUITE) || STRESS;
	private static final String FIRST_SCENE = STRESS ? SUITE : MOTION ? "camera_pan" : SCENE1_NAME;
	private static final int POLL_HZ = Integer.getInteger("ephemera.bench.pollHz", 1000);
	private static long lastPoll;
	private static int lastX, lastY, dx, dy, swings, attacks, ungrabbed, hurtObserved;
	private static LivingEntity attacked;
	private static int positionPackets, movingSamples, repeatedSamples, lastTargetFrame = -2;
	private static double renderedX, renderedY, renderedZ;
	private static double attackX, attackZ, maxTargetDisplacement;
	private static double startX, previousX, travel;
	private static final int REFRESH_HZ = MOTION ? Integer.getInteger("ephemera.bench.refreshHz", 0) : 0;
	private static final CameraPan CAMERA_PAN = MOTION ? new CameraPan() : null;
	private static final long[] COMPLETION_DELTAS = MOTION ? new long[FRAME_DELTAS.length] : null;
	private static long lastCompletionNs;
	private static int completedIntervals;
	private static boolean ticked;
	private static int motionTicks;
	private static int unfocusedFrames;
	private static int fluidStep = 0;
	private static int startLoadedChunks = 0;
	private static int maxLoadedChunks = 0;

	// Per-scene telemetry baselines
	private static long sceneStartAllocBytes = 0L;
	private static long sceneStartGcCount = 0L;
	private static int sceneStartLoadedChunks = 0;
	private static long sceneStartGcTimeMs = 0L;
	private static long sceneStartCycles, sceneStartCycleMs;
	private static long sceneMeasureStartNs = 0L;
	private static long sceneMeasureStartEpochMs = 0L;
	private static long renderThreadId = -1L;
	private static final ThreadMXBean THREAD_MX =
		ManagementFactory.getThreadMXBean() instanceof ThreadMXBean t ? t : null;

	// Scene 3 chunk burst tracking
	private static long chunkBurstStartNs = 0L;
	private static long chunkBurstDoneNs = 0L;

	// Opening the inventory happens before the steady-state GUI sample window.
	private static long inventoryOpenStartNs, inventorySetupNs, inventoryFirstRenderNs;

	// Particle spawn toggle for Scene 2
	private static boolean spawnStressParticles = false;

	// These buckets only indicate changes to the selected collector counters. G1 remark
	// pauses can still occur in the noGc bucket. Correlate the endpoint with GCPhasePause.
	private static long frameLastGcCount = 0L;
	private static long gcFrameMaxNs = 0L;
	private static long noGcFrameMaxNs = 0L;
	private static long noGcFrameMaxEndNs;
	private static long gcFrameRenderMaxNs = 0L;
	private static long noGcFrameRenderMaxNs = 0L;

	private static Recording activeRecording = null;
	private static final Map<String, Map<String, Object>> SCENE_RESULTS = new LinkedHashMap<>();

	@Override
	public void onInitializeClient() {
		LOGGER.info("BenchProbe active: label={} backend={} duration={}s jfr={}", LABEL, BACKEND, DURATION_SEC, JFR_ENABLED);
		hideGlExtensions();
	}

	/**
	 * Imitates older GPUs. {@code -Dephemera.bench.glHide=buffer_storage,multi_draw_indirect} clears
	 * vanilla's {@code GlDevice.USE_GL_ARB_*} switches before the device is created.
	 */
	private static void hideGlExtensions() {
		for (String name : System.getProperty("ephemera.bench.glHide", "").split("[,+]")) {
			if (name.isBlank()) continue;
			try {
				var field = glDeviceClass().getDeclaredField("USE_GL_ARB_" + name);
				field.setAccessible(true);
				field.setBoolean(null, false);
				LOGGER.info("Hiding GL_ARB_{}", name);
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException("Cannot hide GL_ARB_" + name, e);
			}
		}
	}

	private static Class<?> glDeviceClass() throws ClassNotFoundException {
		try {
			return Class.forName("com.mojang.blaze3d.opengl.GlDevice");
		} catch (ClassNotFoundException e) {
			return Class.forName("com.mojang.renderpearl.backend.opengl.GlDevice"); // 26.3 and later
		}
	}

	public static void onRenderFrameStart() {
		if (!measuringFrames) {
			currentRenderStartNs = 0L;
			return;
		}
		currentRenderStartNs = System.nanoTime();
		if (!Minecraft.getInstance().isWindowActive()) unfocusedFrames++;
		if (MOTION) {
			Minecraft mc = Minecraft.getInstance();
			CAMERA_PAN.renderStarted(currentRenderStartNs);
			CAMERA_PAN.interpolation(motionTicks, mc.getDeltaTracker().getGameTimeDeltaPartialTick(false));
		}
	}

	public static void onRenderFrameEnd() {
		if (!measuringFrames) {
			if (phase == Phase.SCENE4_SETTLE && inventoryOpenStartNs != 0L && inventoryFirstRenderNs == 0L) {
				inventoryFirstRenderNs = System.nanoTime() - inventoryOpenStartNs;
			}
			return;
		}
		GpuPassTimer.endFrame();
		long now = System.nanoTime();
		long gcCount = GC.count();
		boolean gcDuringFrame = gcCount != frameLastGcCount;
		if (MOTION) CAMERA_PAN.renderEnded(now - sceneMeasureStartNs, gcDuringFrame);
		frameLastGcCount = gcCount;
		if (currentRenderStartNs != 0L) {
			long renderDt = now - currentRenderStartNs;
			if (renderDt > 0L) {
				if (renderCount < RENDER_DURATIONS.length) {
					RENDER_DURATIONS[renderCount++] = renderDt;
				} else {
					truncatedRenderFrames++;
				}
				if (gcDuringFrame && renderDt > gcFrameRenderMaxNs) {
					gcFrameRenderMaxNs = renderDt;
				}
				if (!gcDuringFrame && renderDt > noGcFrameRenderMaxNs) {
					noGcFrameRenderMaxNs = renderDt;
				}
			}
		}
		currentRenderStartNs = 0L;
		if (lastFrameNs != 0L) {
			long dt = now - lastFrameNs;
			if (dt > 0L) {
				if (frameCount < FRAME_DELTAS.length) {
					FRAME_DELTAS[frameCount++] = dt;
					if (AbSwitch.ENABLED) AbSwitch.frame(now, dt, renderCount > 0 ? RENDER_DURATIONS[renderCount - 1] : 0L, currentRenderAllocBytes());
				} else {
					truncatedFrames++;
				}
				if (gcDuringFrame && dt > gcFrameMaxNs) {
					gcFrameMaxNs = dt;
				}
				if (!gcDuringFrame && dt > noGcFrameMaxNs) {
					noGcFrameMaxNs = dt;
					noGcFrameMaxEndNs = now;
				}
			}
		}
		lastFrameNs = now;

		if (motionMode != 0) {
			Minecraft mc = Minecraft.getInstance();
			if (mc.player != null) {
				double t = (now - sweepStartNs) / 1_000_000_000.0;
				switch (motionMode) {
					case 5 -> CAMERA_PAN.observe(mc.gameRenderer.mainCamera().yRot());
					case 1 -> {
						float yaw = (float) ((t * 36.0) % 360.0);
						mc.player.setYRot(yaw);
						mc.player.setXRot(16.0f);
					}
					case 2 -> {
						// High-velocity PvP mouse flicks + rapid whip-pans + subtle strafing across section borders
						float yaw = (float) ((Math.sin(t * 7.3) * 180.0 + Math.cos(t * 13.7) * 95.0 + t * 240.0) % 360.0);
						float pitch = (float) Math.max(-72.0, Math.min(72.0, Math.sin(t * 5.9) * 44.0 + Math.cos(t * 11.3) * 18.0));
						double sx = 0.5 + Math.sin(t * 1.9) * 10.0;
						double sz = 0.5 + Math.cos(t * 1.4) * 10.0;
						mc.player.absSnapTo(sx, 128.0, sz, yaw, pitch);
					}
					case 3 -> {
						// Fast elytra-speed flight across chunks (96 blocks/sec = 6 chunks/sec) + banking camera
						float yaw = (float) (-90.0 + Math.sin(t * 2.4) * 22.0);
						float pitch = (float) (18.0 + Math.cos(t * 1.8) * 8.0);
						mc.player.setYRot(yaw);
						mc.player.setXRot(pitch);
					}
					case 6 -> {
						mc.player.setYRot((float) (Math.sin(t * 1.7) * 28.0));
						mc.player.setXRot((float) (6.0 + Math.sin(t * 2.3) * 5.0));
					}
					case 4 -> {
						// Worldgen frontier exploration sweep
						float yaw = (float) (-90.0 + Math.sin(t * 1.9) * 28.0);
						float pitch = (float) (20.0 + Math.cos(t * 1.3) * 6.0);
						mc.player.setYRot(yaw);
						mc.player.setXRot(pitch);
					}
				}
			}
		}
	}

	public static void markFramePhase(int phase) {
		if (MOTION && measuringFrames) CAMERA_PAN.mark(phase, System.nanoTime());
	}

	public static void markFrameTail(int phase) {
		if (MOTION && measuringFrames) CAMERA_PAN.markTail(phase, System.nanoTime());
	}

	// Observe server corrections and the resulting rendered positions only for the
	// mob under the crosshair at attack time. Never join samples across off-screen gaps.
	public static void observeMovement(ClientboundMoveEntityPacket packet) {
		if (measuringFrames && attacked != null && packet.hasPosition()
				&& packet.getEntity(attacked.level()) == attacked) positionPackets++;
	}

	public static void observeTarget(Entity entity, EntityRenderState state) {
		if (!measuringFrames || entity != attacked) return;
		// Match the endpoints actually interpolated in EntityRenderer.extractRenderState.
		if (lastTargetFrame + 1 == renderCount && (entity.xOld != entity.getX()
				|| entity.yOld != entity.getY() || entity.zOld != entity.getZ())) {
			movingSamples++;
			if (state.x == renderedX && state.y == renderedY && state.z == renderedZ) repeatedSamples++;
		}
		lastTargetFrame = renderCount;
		renderedX = state.x;
		renderedY = state.y;
		renderedZ = state.z;
	}

	public static int mouseDeltaX() { return dx; }
	public static int mouseDeltaY() { return dy; }

	public static void onMouseSample() {
		dx = dy = 0;
		if (!MOTION || !measuringFrames) return;
		long now = System.nanoTime();
		CAMERA_PAN.mouseSample(now, ticked);
		ticked = false;
		Minecraft mc = Minecraft.getInstance();
		if (STRESS) {
			if (!mc.hasSingleplayerServer() || mc.player == null || !mc.mouseHandler.isMouseGrabbed()) {
				ungrabbed++;
				return;
			}
			// Difference of integer positions is the sum of all reports since the last read.
			// Vary report cadence independently of FPS, including zero-report frames.
			long poll = (now - sceneMeasureStartNs) * POLL_HZ / 1_000_000_000L;
			if (poll == lastPoll) return;
			lastPoll = poll;
			double t = (double) poll / POLL_HZ;
			int x = CameraPan.trackingX(t);
			int y = (int) Math.round(36 * Math.sin(5.9 * t) + 6 * Math.sin(31 * t));
			dx = x - lastX;
			dy = y - lastY;
			lastX = x;
			lastY = y;
		} else if (motionMode == 5 && mc.player != null) {
			// Apply this frame's delta before camera extraction, at the same point as input.
			float yaw = CAMERA_PAN.advance(mc.getDeltaTracker().getGameTimeDeltaTicks());
			mc.player.absSnapTo(0.5, 128.0, 0.5, yaw, 16.0f);
		}
	}

	/** Include the pre-present pacing wait, which occurs after GameRenderer.render returns. */
	public static void onFrameComplete() {
		GpuPassTimer.nextFrame();
		LoadTimes.frame();
		if (!MOTION || !measuringFrames) return;
		long now = System.nanoTime();
		CAMERA_PAN.frameComplete(now);
		if (lastCompletionNs != 0 && completedIntervals < COMPLETION_DELTAS.length) {
			COMPLETION_DELTAS[completedIntervals++] = now - lastCompletionNs;
		}
		lastCompletionNs = now;
	}

	public static float tickMillis() {
		return measuringFrames ? TICK_MS : 0f;
	}

	public static void onClientTick() {
		AbSwitch.tick();
		ticked = true;
		if (MOTION) motionTicks++;
		Minecraft mc = Minecraft.getInstance();
		if (STRESS && !mc.hasSingleplayerServer()) return;
		if (phase == Phase.DONE) {
			return;
		}
		if (renderThreadId == -1L) {
			renderThreadId = Thread.currentThread().threadId();
		}
		// Keep vanilla's 60s AFK framerate throttle from firing during long multi-scene stress suites.
		mc.getFramerateLimitTracker().onInputReceived();

		long now = System.nanoTime();
		phaseTicks++;

		switch (phase) {
			case WAIT_FOR_WORLD -> {
				if (mc.level != null && mc.player != null && mc.getConnection() != null) {
					enter(ATTACH ? Phase.ATTACH_SETTLE : Phase.INIT_WORLD, now);
				}
			}
			case INIT_WORLD -> {
				if (phaseTicks == 1) {
					mc.options.enableVsync().set(VSYNC_ENABLED);
					boolean nativeLimit = FPS_CAP > 0 && FPS_CAP < 260 && FPS_CAP % 10 == 0;
					mc.options.framerateLimit().set(nativeLimit ? FPS_CAP : 260);
					if (!nativeLimit && FPS_CAP > 0 && !FabricLoader.getInstance().isModLoaded("ephemera")) {
						// Other targets have no separate cap setting. Avoid slider rounding.
						mc.getFramerateLimitTracker().setFramerateLimit(FPS_CAP);
					}
					mc.options.inactivityFpsLimit().set(InactivityFpsLimit.MINIMIZED);
					mc.options.guiScale().set(3);
					setRenderDistance(mc, VISTA_RD);
					mc.gui.setScreen(null);
					// The copied benchmark world uses commands to drive the workload. Logging
					// every teleport, fill and summon can block the render thread on file I/O.
					send(mc, "gamerule minecraft:log_admin_commands false");
					send(mc, "gamerule minecraft:send_command_feedback false");
					send(mc, "gamemode creative");
					send(mc, "difficulty peaceful");
					send(mc, "time set 6000");
					send(mc, "weather clear 999999");
					send(mc, "gamerule minecraft:advance_time false");
					send(mc, "gamerule minecraft:advance_weather false");
					send(mc, "gamerule minecraft:spawn_mobs false");
					send(mc, "tp @s 0.5 128.0 0.5 0 16");
				}
				if (phaseTicks >= 20) {
					enter(Phase.WARMUP, now);
				}
			}
			case WARMUP -> {
				// Wait for initial chunk compilation + JIT warmup (at least 4s, up to 12s or 24s at high RD)
				double elapsed = (now - phaseStartNs) / 1e9;
				double maxWait = VISTA_RD > 20 ? 24.0 : 12.0;
				if (LoadTimes.ENABLED) {
					if (LoadTimes.done() || elapsed > 180.0) enter(Phase.FINISH, now);
					return;
				}
				boolean chunksReady = mc.levelRenderer != null && mc.levelRenderer.hasRenderedAllSections();
				if (elapsed >= maxWait || (elapsed >= 4.0 && chunksReady)) {
					if (SPARK_ENABLED && FabricLoader.getInstance().isModLoaded("spark")) {
						send(mc, "sparkc profiler start --thread *");
						send(mc, "spark profiler start --thread *");
					}
					enter(PVP_CROWD ? Phase.PVP_ARENA_SETUP
						: SERVER ? Phase.SERVER_SETUP
						: "gameplay".equals(SUITE) ? Phase.G1_MOUSE_SETUP : Phase.SCENE1_SETUP, now);
				}
			}
			case SCENE1_SETUP -> {
				mc.gui.setScreen(null);
				setRenderDistance(mc, VISTA_RD);
				if (mc.player != null) {
					mc.player.absSnapTo(0.5, 128.0, 0.5, 0.0f, 16.0f);
				}
				if (FLIGHT) {
					mc.player.getAbilities().flying = true;
					mc.player.onUpdateAbilities();
				} else if (COMBAT) {
					// A short lane and backstop let hits move the targets without losing them.
					send(mc, "fill -5 127 -2 5 127 4 minecraft:stone");
					send(mc, "fill -5 128 4 5 130 4 minecraft:glass");
					for (int i = -3; i <= 3; i++) {
						send(mc, "summon minecraft:cow " + (i + .5) + " 128 2.2 {Silent:1b}");
					}
					send(mc, "gamemode survival");
				}
				enter(Phase.SCENE1_SETTLE, now);
			}
			case SCENE1_SETTLE -> {
				// Hold the pan's viewpoint during warmup. Creative players can otherwise
				// fall to ground level and trigger a second visibility rebuild on frame one.
				if (MOTION && mc.player != null) {
					mc.player.absSnapTo(0.5, 128.0, 0.5, FLIGHT ? -90.0f : 0.0f, 16.0f);
				}
				if (!MOTION && phaseTicks == 10) {
					captureScreenshot(mc, "scene1_terrain_vista");
				}
				if (phaseTicks >= (MOTION ? 100 : 30)) {
					motionMode = MOTION ? 5 : 1;
					sweepStartNs = now;
					if (STRESS) startX = previousX = mc.player.getX();
					beginMeasure(FIRST_SCENE, now);
					enter(Phase.SCENE1_MEASURE, now);
				}
			}
			case SCENE1_MEASURE -> {
				if (STRESS) {
					travel += Math.abs(mc.player.getX() - previousX);
					previousX = mc.player.getX();
				}
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					motionMode = 0;
					endMeasure(FIRST_SCENE, now, STRESS ? Map.of(
						"syntheticPollHz", POLL_HZ, "syntheticReports", lastPoll,
						"ungrabbedSamples", ungrabbed, "attackAttempts", swings, "targetedAttacks", attacks,
						"targetHurtTicks", hurtObserved, "maxHurtDisplacementBlocks", maxTargetDisplacement,
						"travelXBlocks", travel, "displacementXBlocks", mc.player.getX() - startX) : null);
					enter(MOTION ? Phase.FINISH : Phase.SCENE2_SETUP, now);
				} else if (STRESS) {
					if (FLIGHT) {
						mc.player.setDeltaMovement(4.8, 0, 0);
					} else {
						tickCombat(mc);
					}
				}
			}
			case SCENE2_SETUP -> {
				if (phaseTicks == 1) {
					mc.gui.setScreen(null);
					setRenderDistance(mc, 16);
					return;
				}
				if (phaseTicks < 6) {
					return;
				}
				// Build deterministic arena after view-distance change settles so allChanged() never races /fill.
				send(mc, "kill @e[type=!player]");
				send(mc, "tp @s 0.5 130.0 0.5 0 12");
				// Platform & occlusion wall at z=+10 (40 entities behind wall at z=+14, 40 visible at z=+5)
				send(mc, "fill -18 129 -2 18 129 22 minecraft:stone");
				send(mc, "fill -16 130 10 16 136 10 minecraft:stone");
				// Visible & occluded chests
				send(mc, "fill -8 130 6 7 131 6 minecraft:chest[facing=north]");
				send(mc, "fill -8 130 14 7 131 14 minecraft:chest[facing=north]");
				// Spawn 40 visible pigs and 40 wall-occluded pigs (NoAI so deterministic!)
				for (int i = 0; i < 40; i++) {
					double x = -7.5 + (i % 16) * 1.0;
					double zVis = 4.5 + (i / 16) * 0.9;
					double zOcc = 12.5 + (i / 16) * 0.9;
					send(mc, String.format("summon minecraft:pig %.1f 130.0 %.1f {NoAI:1b,Silent:1b}", x, zVis));
					send(mc, String.format("summon minecraft:pig %.1f 130.0 %.1f {NoAI:1b,Silent:1b}", x, zOcc));
				}
				// Enchanted PvP hotbar & armor (stresses GUI item atlas + glint!)
				send(mc, "item replace entity @s armor.head with minecraft:netherite_helmet[minecraft:enchantments={\"minecraft:protection\":4}]");
				send(mc, "item replace entity @s armor.chest with minecraft:netherite_chestplate[minecraft:enchantments={\"minecraft:protection\":4}]");
				send(mc, "item replace entity @s armor.legs with minecraft:netherite_leggings[minecraft:enchantments={\"minecraft:protection\":4}]");
				send(mc, "item replace entity @s armor.feet with minecraft:netherite_boots[minecraft:enchantments={\"minecraft:protection\":4}]");
				send(mc, "item replace entity @s hotbar.0 with minecraft:netherite_sword[minecraft:enchantments={\"minecraft:sharpness\":5}]");
				send(mc, "item replace entity @s hotbar.1 with minecraft:enchanted_golden_apple 64");
				send(mc, "item replace entity @s hotbar.2 with minecraft:bow[minecraft:enchantments={\"minecraft:power\":5}]");
				send(mc, "item replace entity @s hotbar.3 with minecraft:trident[minecraft:enchantments={\"minecraft:loyalty\":3}]");
				send(mc, "item replace entity @s hotbar.4 with minecraft:netherite_pickaxe[minecraft:enchantments={\"minecraft:efficiency\":5}]");
				send(mc, "item replace entity @s hotbar.5 with minecraft:compass");
				send(mc, "item replace entity @s hotbar.6 with minecraft:clock");
				spawnStressParticles = true;
				enter(Phase.SCENE2_SETTLE, now);
			}
			case SCENE2_SETTLE -> {
				tickStressParticles(mc);
				if (mc.player != null) {
					mc.player.absSnapTo(0.5, 130.0, 0.5, 0.0f, 12.0f);
				}
				if (phaseTicks == 20) {
					captureScreenshot(mc, "scene2_dense_crowd");
				}
				if (phaseTicks >= 35) {
					beginMeasure("dense_world_crowd", now);
					enter(Phase.SCENE2_MEASURE, now);
				}
			}
			case SCENE2_MEASURE -> {
				tickStressParticles(mc);
				if (mc.player != null) {
					mc.player.absSnapTo(0.5, 130.0, 0.5, 0.0f, 12.0f);
				}
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					spawnStressParticles = false;
					endMeasure("dense_world_crowd", now, null);
					enter(Phase.SCENE3_SETUP, now);
				}
			}
			case SCENE3_SETUP -> {
				// Chunk streaming / meshing burst: jump 384 blocks away at VISTA_RD and measure full chunk build + 1% lows!
				setRenderDistance(mc, VISTA_RD);
				send(mc, "kill @e[type=!player]");
				send(mc, "tp @s 384.5 135.0 384.5 45 20");
				chunkBurstStartNs = now;
				chunkBurstDoneNs = 0L;
				beginMeasure("chunk_rebuild_burst", now);
				enter(Phase.SCENE3_MEASURE, now);
			}
			case SCENE3_MEASURE -> {
				if (chunkBurstDoneNs == 0L && phaseTicks >= 5
					&& mc.levelRenderer != null && mc.levelRenderer.hasRenderedAllSections()) {
					chunkBurstDoneNs = now;
				}
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					double burstMs = chunkBurstDoneNs > 0L
						? (chunkBurstDoneNs - chunkBurstStartNs) / 1_000_000.0
						: (now - chunkBurstStartNs) / 1_000_000.0;
					Map<String, Object> extra = new LinkedHashMap<>();
					extra.put("chunkBurstCompleteMs", round3(burstMs));
					extra.put("chunkBurstCompletedInWindow", chunkBurstDoneNs > 0L);
					endMeasure("chunk_rebuild_burst", now, extra);
					enter(Phase.SCENE4_SETUP, now);
				}
			}
			case SCENE4_SETUP -> {
				setRenderDistance(mc, 16);
				if (mc.player != null) {
					inventoryOpenStartNs = System.nanoTime();
					mc.gui.setScreen(new InventoryScreen(mc.player));
					inventorySetupNs = System.nanoTime() - inventoryOpenStartNs;
				}
				enter(Phase.SCENE4_SETTLE, now);
			}
			case SCENE4_SETTLE -> {
				if (phaseTicks == 15) {
					captureScreenshot(mc, "scene4_gui_pvp_hud");
				}
				if (phaseTicks >= 20) {
					beginMeasure("gui_pvp_hud", now);
					enter(Phase.SCENE4_MEASURE, now);
				}
			}
			case SCENE4_MEASURE -> {
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					endMeasure("gui_pvp_hud", now, inventoryFirstRenderNs == 0L ? null : Map.of(
						"inventorySetupMs", round3(inventorySetupNs / 1e6),
						"inventoryFirstRenderMs", round3(inventoryFirstRenderNs / 1e6)));
					mc.gui.setScreen(null);
					enter("all".equals(SUITE) ? Phase.G1_MOUSE_SETUP : Phase.FINISH, now);
				}
			}
			// ---- Real-world gameplay & stutter stress suite ----
			case G1_MOUSE_SETUP -> {
				if (phaseTicks == 1) {
					mc.gui.setScreen(null);
					setRenderDistance(mc, VISTA_RD);
					return;
				}
				if (phaseTicks < 6) {
					return;
				}
				send(mc, "kill @e[type=!player]");
				send(mc, "tp @s 0.5 128.0 0.5 0 16");
				// Place nearby entities & chests in all 4 directions around player so 360° whip-pans hit frustum + occlusion
				for (int i = 0; i < 24; i++) {
					double ang = (i / 24.0) * Math.PI * 2.0;
					double ex = 0.5 + Math.cos(ang) * 14.0;
					double ez = 0.5 + Math.sin(ang) * 14.0;
					send(mc, String.format("summon minecraft:pig %.1f 128.0 %.1f {NoAI:1b,Silent:1b}", ex, ez));
				}
				enter(Phase.G1_MOUSE_SETTLE, now);
			}
			case G1_MOUSE_SETTLE -> {
				if (phaseTicks >= 25) {
					motionMode = 2;
					sweepStartNs = now;
					beginMeasure("mouse_whip_flick", now);
					enter(Phase.G1_MOUSE_MEASURE, now);
				}
			}
			case G1_MOUSE_MEASURE -> {
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					motionMode = 0;
					endMeasure("mouse_whip_flick", now, null);
					enter(Phase.G2_FLUID_SETUP, now);
				}
			}
			case G2_FLUID_SETUP -> {
				if (phaseTicks == 1) {
					mc.gui.setScreen(null);
					setRenderDistance(mc, 16);
					return;
				}
				if (phaseTicks < 6) {
					return;
				}
				send(mc, "kill @e[type=!player]");
				send(mc, "tp @s 0.5 134.0 0.5 0 28");
				// Build terraced stone basin + fluid ledge spanning section boundaries (y=124..132, z=4..20)
				send(mc, "fill -10 124 4 10 124 20 minecraft:stone");
				send(mc, "fill -10 125 4 -10 128 20 minecraft:stone");
				send(mc, "fill 10 125 4 10 128 20 minecraft:stone");
				send(mc, "fill -10 125 20 10 128 20 minecraft:stone");
				send(mc, "fill -9 125 5 9 133 19 minecraft:air");
				send(mc, "fill -8 129 12 8 129 14 minecraft:stone");
				fluidStep = 0;
				enter(Phase.G2_FLUID_SETTLE, now);
			}
			case G2_FLUID_SETTLE -> {
				if (mc.player != null) {
					mc.player.absSnapTo(0.5, 134.0, 0.5, 0.0f, 28.0f);
				}
				if (phaseTicks >= 25) {
					beginMeasure("block_fluid_storm", now);
					enter(Phase.G2_FLUID_MEASURE, now);
				}
			}
			case G2_FLUID_MEASURE -> {
				if (mc.player != null) {
					mc.player.absSnapTo(0.5, 134.0, 0.5, 0.0f, 28.0f);
				}
				if (phaseTicks % 2 == 0) {
					int k = fluidStep++;
					int col = -6 + (k % 7) * 2;
					if ((k & 1) == 0) {
						// Rapid block + light-emitter + leaf + flowing water/lava placement
						String block = switch ((k >>> 1) % 4) {
							case 0 -> "minecraft:glowstone";
							case 1 -> "minecraft:oak_leaves[persistent=true]";
							case 2 -> "minecraft:redstone_block";
							default -> "minecraft:glass";
						};
						send(mc, String.format("fill %d 125 8 %d 128 10 %s", col, col + 1, block));
						String fluid = ((k >>> 1) & 1) == 0 ? "minecraft:water" : "minecraft:lava";
						send(mc, String.format("setblock %d 130 13 %s", col, fluid));
					} else {
						// Rapid block breaking + fluid removal triggering drainage, relighting, and section rebuilds
						send(mc, String.format("fill %d 125 8 %d 128 10 minecraft:air", col, col + 1));
						send(mc, String.format("setblock %d 130 13 minecraft:air", col));
					}
				}
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					endMeasure("block_fluid_storm", now, null);
					captureScreenshot(mc, "scene_g2_block_fluid_storm");
					enter(Phase.G3_FLIGHT_SETUP, now);
				}
			}
			case G3_FLIGHT_SETUP -> {
				if (phaseTicks == 1) {
					mc.gui.setScreen(null);
					setRenderDistance(mc, VISTA_RD);
					return;
				}
				if (phaseTicks < 6) {
					return;
				}
				send(mc, "tp @s 0.5 138.0 0.5 -90 18");
				enter(Phase.G3_FLIGHT_SETTLE, now);
			}
			case G3_FLIGHT_SETTLE -> {
				if (phaseTicks >= 20) {
					motionMode = 3;
					sweepStartNs = now;
					startLoadedChunks = mc.level != null ? mc.level.getChunkSource().getLoadedChunksCount() : 0;
					maxLoadedChunks = startLoadedChunks;
					beginMeasure("chunk_flight_load", now);
					enter(Phase.G3_FLIGHT_MEASURE, now);
				}
			}
			case G3_FLIGHT_MEASURE -> {
				double elapsedSec = (now - phaseStartNs) / 1e9;
				// Elytra-speed 96 blocks/sec (+6 chunks/sec) streaming across loaded & fresh chunks
				if (phaseTicks % 2 == 0) {
					double nx = 0.5 + elapsedSec * 96.0;
					send(mc, String.format("tp @s %.1f 138.0 0.5", nx));
				}
				if (mc.level != null) {
					maxLoadedChunks = Math.max(maxLoadedChunks, mc.level.getChunkSource().getLoadedChunksCount());
				}
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					motionMode = 0;
					Map<String, Object> extra = new LinkedHashMap<>();
					extra.put("maxLoadedChunks", maxLoadedChunks);
					endMeasure("chunk_flight_load", now, extra);
					enter(Phase.G4_WORLDGEN_SETUP, now);
				}
			}
			case G4_WORLDGEN_SETUP -> {
				if (phaseTicks == 1) {
					mc.gui.setScreen(null);
					setRenderDistance(mc, 16);
					return;
				}
				if (phaseTicks < 6) {
					return;
				}
				// Jump far into ungenerated frontier so server worldgen (NoiseChunk/Biomes/Aquifer/Light) runs at full load
				send(mc, "tp @s 12000.5 142.0 12000.5 -90 20");
				enter(Phase.G4_WORLDGEN_SETTLE, now);
			}
			case G4_WORLDGEN_SETTLE -> {
				if (phaseTicks >= 10) {
					motionMode = 4;
					sweepStartNs = now;
					startLoadedChunks = mc.level != null ? mc.level.getChunkSource().getLoadedChunksCount() : 0;
					maxLoadedChunks = startLoadedChunks;
					beginMeasure("worldgen_frontier", now);
					enter(Phase.G4_WORLDGEN_MEASURE, now);
				}
			}
			case G4_WORLDGEN_MEASURE -> {
				double elapsedSec = (now - phaseStartNs) / 1e9;
				if (phaseTicks % 2 == 0) {
					double nx = 12000.5 + elapsedSec * 48.0;
					send(mc, String.format("tp @s %.1f 142.0 12000.5", nx));
				}
				if (mc.level != null) {
					maxLoadedChunks = Math.max(maxLoadedChunks, mc.level.getChunkSource().getLoadedChunksCount());
				}
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					motionMode = 0;
					Map<String, Object> extra = new LinkedHashMap<>();
					extra.put("loadedChunksEnd", mc.level != null ? mc.level.getChunkSource().getLoadedChunksCount() : 0);
					extra.put("maxLoadedChunks", maxLoadedChunks);
					endMeasure("worldgen_frontier", now, extra);
					captureScreenshot(mc, "scene_g4_worldgen_frontier");
					enter(Phase.FINISH, now);
				}
			}
			case SERVER_SETUP -> {
				if (phaseTicks == 1) {
					mc.gui.setScreen(null);
					setRenderDistance(mc, 10);
				} else if (phaseTicks >= 6 && arenaLoaded(mc)) {
					if (WATER) setupWater(mc);
					else setupServer(mc);
					enter(Phase.SERVER_SETTLE, now);
				}
			}
			case SERVER_SETTLE -> {
				if (WATER) tickWater(mc);
				else tickServer(mc);
				// Real mouse movement before the sway starts would aim the scene somewhere else.
				mc.player.absSnapTo(0.5, 130.0, 0.5, 0.0f, WATER ? 24.0f : 6.0f);
				if (phaseTicks == 190) {
					captureScreenshot(mc, "scene_" + SERVER_SCENE);
				}
				// Advancement toasts and their chat lines are gone after ten seconds.
				if (phaseTicks >= 200) {
					motionMode = 6;
					sweepStartNs = now;
					beginMeasure(SERVER_SCENE, now);
					enter(Phase.SERVER_MEASURE, now);
				}
			}
			case SERVER_MEASURE -> {
				if (WATER) tickWater(mc);
				else tickServer(mc);
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					motionMode = 0;
					endMeasure(SERVER_SCENE, now, Map.of("unfocusedFrames", unfocusedFrames,
						"dead", mc.player.isDeadOrDying()));
					captureScreenshot(mc, "scene_" + SERVER_SCENE + "_end");
					enter(Phase.FINISH, now);
				}
			}
			case PVP_ARENA_SETUP -> {
				if (phaseTicks == 1) {
					mc.gui.setScreen(null);
					setRenderDistance(mc, 10);
				} else if (phaseTicks >= 6 && arenaLoaded(mc)) {
					setupPvpArena(mc);
					enter(Phase.PVP_DUEL_SETUP, now);
				}
			}
			case PVP_DUEL_SETUP -> {
				if (phaseTicks == 1) {
					spawnPvpMannequins(mc, 2);
					enter(Phase.PVP_DUEL_SETTLE, now);
				}
			}
			case PVP_DUEL_SETTLE -> {
				tickPvpCrowd(mc, 2, false);
				mc.player.absSnapTo(0.5, 130.0, 0.5, 0.0f, 8.0f);
				if (phaseTicks == 195) captureScreenshot(mc, "scene_pvp_duel_2");
				if (phaseTicks >= 200) {
					resetPvpCounters();
					motionMode = 6;
					sweepStartNs = now;
					beginMeasure("pvp_duel_2", now);
					enter(Phase.PVP_DUEL_MEASURE, now);
				}
			}
			case PVP_DUEL_MEASURE -> {
				tickPvpCrowd(mc, 2, true);
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					motionMode = 0;
					endMeasure("pvp_duel_2", now, pvpExtraMetrics(mc, 2));
					enter(Phase.PVP_CROWD24_SETUP, now);
				}
			}
			case PVP_CROWD24_SETUP -> {
				if (phaseTicks == 1) {
					spawnPvpMannequins(mc, 24);
					enter(Phase.PVP_CROWD24_SETTLE, now);
				}
			}
			case PVP_CROWD24_SETTLE -> {
				tickPvpCrowd(mc, 24, false);
				mc.player.absSnapTo(0.5, 130.0, 0.5, 0.0f, 8.0f);
				if (phaseTicks == 75) captureScreenshot(mc, "scene_pvp_crowd_24");
				if (phaseTicks >= 80) {
					resetPvpCounters();
					motionMode = 6;
					sweepStartNs = now;
					beginMeasure("pvp_crowd_24", now);
					enter(Phase.PVP_CROWD24_MEASURE, now);
				}
			}
			case PVP_CROWD24_MEASURE -> {
				tickPvpCrowd(mc, 24, true);
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					motionMode = 0;
					endMeasure("pvp_crowd_24", now, pvpExtraMetrics(mc, 24));
					enter(Phase.PVP_CROWD48_SETUP, now);
				}
			}
			case PVP_CROWD48_SETUP -> {
				if (phaseTicks == 1) {
					spawnPvpMannequins(mc, 48);
					enter(Phase.PVP_CROWD48_SETTLE, now);
				}
			}
			case PVP_CROWD48_SETTLE -> {
				tickPvpCrowd(mc, 48, false);
				mc.player.absSnapTo(0.5, 130.0, 0.5, 0.0f, 8.0f);
				if (phaseTicks == 75) captureScreenshot(mc, "scene_pvp_crowd_48");
				if (phaseTicks >= 80) {
					resetPvpCounters();
					motionMode = 6;
					sweepStartNs = now;
					beginMeasure("pvp_crowd_48", now);
					enter(Phase.PVP_CROWD48_MEASURE, now);
				}
			}
			case PVP_CROWD48_MEASURE -> {
				tickPvpCrowd(mc, 48, true);
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					motionMode = 0;
					endMeasure("pvp_crowd_48", now, pvpExtraMetrics(mc, 48));
					captureScreenshot(mc, "scene_pvp_crowd_48_end");
					enter(Phase.FINISH, now);
				}
			}
			case ATTACH_SETTLE -> {
				if (phaseTicks == 1 && Boolean.getBoolean("ephemera.bench.forceUnlimited")) mc.options.framerateLimit().set(260);
				if (phaseTicks % 20 == 0) raiseBorderlessWindow();
				if (now - phaseStartNs >= ATTACH_SETTLE_SEC * 1_000_000_000L) {
					captureScreenshot(mc, "attach");
					motionMode = 6;
					sweepStartNs = now;
					beginMeasure("attach", now);
					enter(Phase.ATTACH_MEASURE, now);
				}
			}
			case ATTACH_MEASURE -> {
				if ((now - phaseStartNs) >= DURATION_SEC * 1_000_000_000L) {
					motionMode = 0;
					int[] entities = {0};
					if (mc.level != null) mc.level.entitiesForRendering().forEach(e -> entities[0]++);
					endMeasure("attach", now, Map.of("unfocusedFrames", unfocusedFrames,
						"dead", mc.player == null || mc.player.isDeadOrDying(), "entities", entities[0],
						"fpsCounter", mc.getFps(), "screen", mc.gui.screen() == null ? "" : mc.gui.screen().getClass().getSimpleName()));
					captureScreenshot(mc, "attach_end");
					enter(Phase.FINISH, now);
				}
			}
			case FINISH -> {
				if (SPARK_ENABLED && FabricLoader.getInstance().isModLoaded("spark")) {
					if (phaseTicks == 1) {
						send(mc, "sparkc healthreport --memory");
						send(mc, "sparkc gc");
						send(mc, "spark tps");
						return;
					}
					if (phaseTicks == 6) {
						send(mc, "sparkc profiler stop --save-to-file");
						send(mc, "spark profiler stop --save-to-file");
						return;
					}
					if (phaseTicks < 240) {
						if (phaseTicks >= 30 && phaseTicks % 10 == 0 && sparkProfilesSaved(mc) >= 2) {
							// Both client & server .sparkprofile dumps are on disk; wait 10 ticks then exit.
							phaseTicks = 235;
						}
						return;
					}
				}
				writeResults(mc);
				enter(Phase.DONE, now);
				releaseScreen();
				mc.stop();
			}
			case DONE -> {}
		}
	}

	private static final String[] SIDEBAR = {
		"Map: |Desert Arena", "Mode: |Sword Duel", " |", "Kills: |12", "Deaths: |3", "Streak: |5",
		"Rating: |1482", "  |", "Opponent: |Player_Two", "Ping: |24ms", "Hits: |0", "Combo: |0",
		"   |", "Time: |0:00", "play.example.net|"};

	private static void setupWater(Minecraft mc) {
		send(mc, "tp @s 0.5 130.0 0.5 0 24");
		send(mc, "fill -20 123 -4 20 123 30 minecraft:white_concrete");
		send(mc, "fill -20 124 -4 20 127 30 minecraft:orange_concrete hollow");
		send(mc, "fill -19 124 -3 19 127 29 minecraft:water");
		send(mc, "fill -8 127 10 -4 131 10 minecraft:red_stained_glass");
		send(mc, "fill 4 127 10 8 131 10 minecraft:blue_stained_glass");
		send(mc, "fill -1 129 1 1 129 1 minecraft:glass");
		send(mc, "fill -3 128 20 3 134 20 minecraft:sandstone");
	}

	/** Pours and removes a fall so sections with water keep rebuilding and re-sorting. */
	private static void tickWater(Minecraft mc) {
		mc.player.absSnapTo(0.5, 130.0, 0.5, mc.player.getYRot(), mc.player.getXRot());
		if (phaseTicks % 40 == 0) {
			send(mc, "setblock 0 134 19 minecraft:" + (phaseTicks % 80 == 0 ? "water" : "air"));
		}
	}

	/** The server refuses to build where chunks are still missing, and the player then falls to death. */
	private static boolean arenaLoaded(Minecraft mc) {
		var server = mc.getSingleplayerServer();
		var level = server == null ? null : server.getLevel(mc.level.dimension());
		if (level == null) return true;
		for (int x = -3; x <= 3; x++) for (int z = -3; z <= 3; z++) if (!level.hasChunk(x, z)) return false;
		return true;
	}

	private static void setupServer(Minecraft mc) {
		send(mc, "kill @e[type=!player]");
		send(mc, "tp @s 0.5 130.0 0.5 0 6");
		send(mc, "fill -18 129 -4 18 129 26 minecraft:smooth_sandstone");
		send(mc, "fill -18 130 26 18 136 26 minecraft:sandstone");
		String enchant = "components:{\"minecraft:enchantments\":{\"minecraft:protection\":4}}";
		String armor = "equipment:{"
			+ "head:{id:\"minecraft:netherite_helmet\"," + enchant + "},"
			+ "chest:{id:\"minecraft:netherite_chestplate\"," + enchant + "},"
			+ "legs:{id:\"minecraft:netherite_leggings\"," + enchant + "},"
			+ "feet:{id:\"minecraft:netherite_boots\"," + enchant + "},"
			+ "mainhand:{id:\"minecraft:netherite_sword\"," + enchant + "},"
			+ "offhand:{id:\"minecraft:shield\"," + enchant + "}}";
		for (int i = 0; i < 12; i++) {
			send(mc, String.format(java.util.Locale.ROOT,
				"summon minecraft:mannequin %.1f 130.0 %.1f {Silent:1b,Rotation:[%df,0f],CustomName:{text:\"Player_%d\",color:\"red\"},CustomNameVisible:1b,%s}",
				-5.5 + (i % 6) * 2.2, 5.0 + (i / 6) * 4.0, 150 + i * 7, i, armor));
		}
		for (int i = 0; i < 4; i++) {
			send(mc, String.format(java.util.Locale.ROOT,
				"summon minecraft:text_display %.1f 134.0 14.0 {billboard:\"center\",text:{text:\"Leaderboard %d\",color:\"gold\",extra:[{text:\"\\n1. Player_One - 4210\",color:\"yellow\"},{text:\"\\n2. Player_Two - 3987\",color:\"white\"},{text:\"\\n3. Player_Three - 3550\",color:\"gray\"}]}}",
				-9.0 + i * 6.0, i));
		}
		for (String item : new String[] {"armor.head with minecraft:netherite_helmet", "armor.chest with minecraft:netherite_chestplate",
				"armor.legs with minecraft:netherite_leggings", "armor.feet with minecraft:netherite_boots",
				"hotbar.0 with minecraft:netherite_sword", "weapon.offhand with minecraft:shield"}) {
			send(mc, "item replace entity @s " + item + "[minecraft:enchantments={\"minecraft:protection\":4}]");
		}
		send(mc, "item replace entity @s hotbar.1 with minecraft:golden_apple 16");
		send(mc, "item replace entity @s hotbar.2 with minecraft:ender_pearl 16");
		send(mc, "scoreboard objectives add bench dummy {text:\"DUELS\",color:\"gold\",bold:true}");
		send(mc, "scoreboard objectives setdisplay sidebar bench");
		for (int i = 0; i < SIDEBAR.length; i++) {
			// Servers address each row through a uniquely named fake player and its team.
			send(mc, "team add bench" + i);
			send(mc, "team join bench" + i + " row" + i);
			send(mc, "scoreboard players set row" + i + " bench " + (SIDEBAR.length - i));
			sidebarRow(mc, i, null);
		}
		send(mc, "gamemode survival");
	}

	private static void sidebarRow(Minecraft mc, int row, String value) {
		String[] parts = SIDEBAR[row].split("\\|", -1);
		send(mc, "team modify bench" + row + " prefix {text:\"" + parts[0] + "\",color:\"white\"}");
		send(mc, "team modify bench" + row + " suffix {text:\"" + (value == null ? parts[1] : value) + "\",color:\"green\"}");
	}

	private static void tickServer(Minecraft mc) {
		if (phaseTicks % 20 == 0) {
			int second = phaseTicks / 20;
			sidebarRow(mc, 13, String.format(java.util.Locale.ROOT, "%d:%02d", second / 60, second % 60));
		}
		if (phaseTicks % 7 == 0) {
			sidebarRow(mc, 10, Integer.toString(phaseTicks / 7));
		}
		if (phaseTicks % 30 == 0) {
			send(mc, "tellraw @s [{text:\"[VIP] \",color:\"aqua\"},{text:\"Player_" + phaseTicks % 11
				+ "\",color:\"green\"},{text:\": good game everyone, " + phaseTicks + "\",color:\"white\"}]");
		}
	}

	private static void setupPvpArena(Minecraft mc) {
		send(mc, "kill @e[type=!player]");
		send(mc, "tp @s 0.5 130.0 0.5 0 8");
		send(mc, "fill -18 129 -4 18 129 26 minecraft:smooth_sandstone");
		send(mc, "fill -18 130 26 18 136 26 minecraft:sandstone");
		send(mc, "fill -18 130 -4 -18 133 26 minecraft:sandstone");
		send(mc, "fill 18 130 -4 18 133 26 minecraft:sandstone");
		send(mc, "fill -18 130 -4 18 133 -4 minecraft:sandstone");
		for (int i = 0; i < 4; i++) {
			send(mc, String.format(java.util.Locale.ROOT,
				"summon minecraft:text_display %.1f 135.0 18.0 {billboard:\"center\",text:{text:\"Leaderboard %d\",color:\"gold\",extra:[{text:\"\\n1. Player_0 - 4210\",color:\"yellow\"},{text:\"\\n2. Player_1 - 3987\",color:\"white\"},{text:\"\\n3. Player_2 - 3550\",color:\"gray\"}]}}",
				-9.0 + i * 6.0, i));
		}
		for (String item : new String[] {"armor.head with minecraft:netherite_helmet", "armor.chest with minecraft:netherite_chestplate",
				"armor.legs with minecraft:netherite_leggings", "armor.feet with minecraft:netherite_boots",
				"hotbar.0 with minecraft:netherite_sword", "weapon.offhand with minecraft:shield"}) {
			send(mc, "item replace entity @s " + item + "[minecraft:enchantments={\"minecraft:protection\":4}]");
		}
		send(mc, "item replace entity @s hotbar.1 with minecraft:golden_apple 16");
		send(mc, "item replace entity @s hotbar.2 with minecraft:ender_pearl 16");
		send(mc, "scoreboard objectives add bench dummy {text:\"PVP ARENA\",color:\"gold\",bold:true}");
		send(mc, "scoreboard objectives setdisplay sidebar bench");
		for (int i = 0; i < SIDEBAR.length; i++) {
			send(mc, "team add bench" + i);
			send(mc, "team join bench" + i + " row" + i);
			send(mc, "scoreboard players set row" + i + " bench " + (SIDEBAR.length - i));
			sidebarRow(mc, i, null);
		}
		String[] teamColors = {"red", "blue", "gold", "aqua"};
		String[] teamTags = {"[RED] ", "[BLU] ", "[VIP] ", "[MVP] "};
		for (int t = 0; t < teamColors.length; t++) {
			send(mc, "team add pvp_" + t);
			send(mc, "team modify pvp_" + t + " color " + teamColors[t]);
			send(mc, "team modify pvp_" + t + " prefix {text:\"" + teamTags[t] + "\",color:\"" + teamColors[t] + "\"}");
		}
		send(mc, "gamemode survival");
	}

	private static String pvpEquipmentNbt(int idx) {
		String ench = "components:{\"minecraft:enchantments\":{\"minecraft:protection\":4}}";
		String sharp = "components:{\"minecraft:enchantments\":{\"minecraft:sharpness\":5}}";
		String dyeRed = "components:{\"minecraft:dyed_color\":11546150}";
		String dyeBlue = "components:{\"minecraft:dyed_color\":3949738}";
		String head, chest, legs, feet;
		switch (idx % 6) {
			case 0 -> {
				head = "{id:\"minecraft:netherite_helmet\"," + ench + "}";
				chest = "{id:\"minecraft:netherite_chestplate\"," + ench + "}";
				legs = "{id:\"minecraft:netherite_leggings\"," + ench + "}";
				feet = "{id:\"minecraft:netherite_boots\"," + ench + "}";
			}
			case 1 -> {
				head = "{id:\"minecraft:diamond_helmet\"," + ench + "}";
				chest = "{id:\"minecraft:diamond_chestplate\"," + ench + "}";
				legs = "{id:\"minecraft:diamond_leggings\"," + ench + "}";
				feet = "{id:\"minecraft:diamond_boots\"," + ench + "}";
			}
			case 2 -> {
				head = "{id:\"minecraft:iron_helmet\"}";
				chest = "{id:\"minecraft:diamond_chestplate\"," + ench + "}";
				legs = "{id:\"minecraft:diamond_leggings\"," + ench + "}";
				feet = "{id:\"minecraft:iron_boots\"}";
			}
			case 3 -> {
				head = "{id:\"minecraft:iron_helmet\"}";
				chest = "{id:\"minecraft:iron_chestplate\"}";
				legs = "{id:\"minecraft:iron_leggings\"}";
				feet = "{id:\"minecraft:iron_boots\"}";
			}
			case 4 -> {
				String dye = (idx & 1) == 0 ? dyeRed : dyeBlue;
				head = "{id:\"minecraft:leather_helmet\"," + dye + "}";
				chest = "{id:\"minecraft:leather_chestplate\"," + dye + "}";
				legs = "{id:\"minecraft:iron_leggings\"}";
				feet = "{id:\"minecraft:iron_boots\"}";
			}
			default -> {
				head = "{id:\"minecraft:golden_helmet\"," + ench + "}";
				chest = "{id:\"minecraft:diamond_chestplate\"," + ench + "}";
				legs = "{id:\"minecraft:netherite_leggings\"," + ench + "}";
				feet = "{id:\"minecraft:diamond_boots\"}";
			}
		}
		String mainhand = switch (idx % 6) {
			case 0 -> "{id:\"minecraft:netherite_sword\"," + sharp + "}";
			case 1 -> "{id:\"minecraft:diamond_sword\"," + sharp + "}";
			case 2 -> "{id:\"minecraft:iron_axe\"}";
			case 3 -> "{id:\"minecraft:bow\"," + sharp + "}";
			case 4 -> "{id:\"minecraft:golden_apple\"}";
			default -> "{id:\"minecraft:trident\"," + sharp + "}";
		};
		String offhand = switch (idx % 4) {
			case 0 -> ",offhand:{id:\"minecraft:shield\"," + ench + "}";
			case 1 -> ",offhand:{id:\"minecraft:shield\"}";
			case 2 -> ",offhand:{id:\"minecraft:totem_of_undying\"}";
			default -> "";
		};
		return "equipment:{head:" + head + ",chest:" + chest + ",legs:" + legs + ",feet:" + feet
			+ ",mainhand:" + mainhand + offhand + "}";
	}

	private static double[] pvpHomeAnchor(int idx, int count) {
		if (count <= 2) {
			return new double[]{idx == 0 ? -1.8 : 2.8, 5.8};
		}
		int cols = count <= 24 ? 8 : 12;
		int col = idx % cols;
		int row = idx / cols;
		double xSpan = count <= 24 ? 14.0 : 18.0;
		double x = 0.5 - xSpan * 0.5 + (col / (double) Math.max(1, cols - 1)) * xSpan;
		double z = 5.5 + row * 3.4;
		return new double[]{x, z};
	}

	private static void spawnPvpMannequins(Minecraft mc, int count) {
		pvpSimTick = 0;
		send(mc, "kill @e[type=minecraft:mannequin]");
		String[] nameColors = {"red", "aqua", "yellow", "green"};
		for (int i = 0; i < count; i++) {
			double[] anchor = pvpHomeAnchor(i, count);
			String eq = pvpEquipmentNbt(i);
			send(mc, String.format(java.util.Locale.ROOT,
				"summon minecraft:mannequin %.2f 130.0 %.2f {Silent:1b,Tags:[\"pvp_bench\"],Rotation:[%df,0f],CustomName:{text:\"Player_%d\",color:\"%s\"},CustomNameVisible:1b,%s}",
				anchor[0], anchor[1], 160 + (i * 17) % 40, i, nameColors[i % nameColors.length], eq));
			send(mc, "team join pvp_" + (i % 4) + " @e[type=minecraft:mannequin,name=Player_" + i + "]");
		}
	}

	private static void resetPvpCounters() {
		PVP_PREV_POS.clear();
		PVP_MOVED_IDS.clear();
		pvpVisibleMax = 0;
	}

	private static int parsePvpIndex(Entity entity) {
		var name = entity.getCustomName();
		if (name == null) return -1;
		String s = name.getString();
		if (!s.startsWith("Player_")) return -1;
		try {
			return Integer.parseInt(s.substring(7));
		} catch (NumberFormatException ignored) {
			return -1;
		}
	}

	private static void tickPvpCrowd(Minecraft mc, int expectedCount, boolean recordMotion) {
		tickServer(mc);
		if (mc.player != null) {
			mc.player.absSnapTo(0.5, 130.0, 0.5, mc.player.getYRot(), mc.player.getXRot());
			mc.player.setHealth(mc.player.getMaxHealth());
		}
		final int tick = ++pvpSimTick;
		var server = mc.getSingleplayerServer();
		if (server != null && mc.level != null) {
			var dim = mc.level.dimension();
			server.execute(() -> {
				ServerLevel level = server.getLevel(dim);
				if (level == null) return;
				for (Entity entity : level.getAllEntities()) {
					if (!(entity instanceof LivingEntity living) || !entity.entityTags().contains("pvp_bench")) continue;
					int idx = parsePvpIndex(entity);
					if (idx < 0) continue;
					double[] anchor = pvpHomeAnchor(idx, expectedCount);
					double phase = idx * 0.73;
					double radiusX = expectedCount <= 2 ? 1.45 : 1.05;
					double radiusZ = expectedCount <= 2 ? 1.05 : 0.85;
					double t = tick * 0.14 + phase;
					double targetX = Math.max(-15.5, Math.min(15.5, anchor[0] + Math.sin(t) * radiusX));
					double targetZ = Math.max(3.8, Math.min(23.5, anchor[1] + Math.sin(t * 2.0) * 0.5 * radiusZ));
					double dxMove = targetX - living.getX();
					double dzMove = targetZ - living.getZ();
					double dist = Math.hypot(dxMove, dzMove);
					if (dist > 0.28) {
						double scale = 0.28 / dist;
						dxMove *= scale;
						dzMove *= scale;
					}
					living.setPos(living.getX() + dxMove, 130.0, living.getZ() + dzMove);
					living.setDeltaMovement(dxMove, 0.0, dzMove);
					float yaw = (float) (Math.toDegrees(Math.atan2(0.5 - living.getX(), 0.5 - living.getZ())) + Math.sin(t * 1.3) * 28.0);
					float pitch = (float) (Math.sin(t * 0.9) * 14.0);
					living.setYRot(-yaw);
					living.setYHeadRot(-yaw);
					living.setYBodyRot(-yaw);
					living.setXRot(pitch);
					if ((tick + idx) % 8 == 0) {
						living.swing(InteractionHand.MAIN_HAND, true);
					}
					if ((tick + idx * 3) % 24 == 0) {
						living.setHealth(living.getMaxHealth());
						living.hurtServer(level, level.damageSources().generic(), 0.01f);
						living.setDeltaMovement(dxMove, 0.0, dzMove);
					}
					if ((idx % 7) == 0) {
						boolean crouch = ((tick + idx * 5) / 30) % 2 == 1;
						living.setPose(crouch ? Pose.CROUCHING : Pose.STANDING);
					}
				}
			});
		}
		if (mc.level != null && recordMotion) {
			int visible = 0;
			int critEmitted = 0;
			for (Entity e : mc.level.entitiesForRendering()) {
				int idx = parsePvpIndex(e);
				if (idx < 0) continue;
				visible++;
				UUID id = e.getUUID();
				double[] prev = PVP_PREV_POS.get(id);
				if (prev != null && (Math.abs(e.getX() - prev[0]) > 1e-4 || Math.abs(e.getZ() - prev[1]) > 1e-4)) {
					PVP_MOVED_IDS.add(id);
				}
				PVP_PREV_POS.put(id, new double[]{e.getX(), e.getZ()});
				if (critEmitted < 12 && (tick + idx) % 6 == 0) {
					mc.level.addParticle(ParticleTypes.CRIT, e.getX(), e.getY() + 1.1, e.getZ(),
						Math.cos(idx + tick) * 0.16, 0.14, Math.sin(idx + tick) * 0.16);
					critEmitted++;
				}
			}
			if (visible > pvpVisibleMax) pvpVisibleMax = visible;
		}
	}

	private static Map<String, Object> pvpExtraMetrics(Minecraft mc, int expectedCount) {
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put("unfocusedFrames", unfocusedFrames);
		extra.put("dead", mc.player == null || mc.player.isDeadOrDying());
		extra.put("expectedMannequins", expectedCount);
		extra.put("visibleMannequins", pvpVisibleMax);
		extra.put("movingMannequins", PVP_MOVED_IDS.size());
		var server = mc.getSingleplayerServer();
		if (server != null) {
			extra.put("serverTickMeanMs", round3(server.getAverageTickTimeNanos() / 1e6));
		}
		return extra;
	}

	private static void tickCombat(Minecraft mc) {
		// Retain vertical motion, collisions and tick interpolation. Never steer at targets.
		mc.player.setSprinting(true);
		mc.player.setDeltaMovement(.28 * Math.cos(phaseTicks * Math.PI / 10),
			mc.player.getDeltaMovement().y, 0);
		if (phaseTicks % 40 == 36) {
			// Replace targets that ran out of reach after knockback.
			send(mc, "summon minecraft:cow 0.5 128 2.0 {Silent:1b,Motion:[0.08d,0.0d,0.0d]}");
		}
		if (phaseTicks % 8 == 0) {
			send(mc, "setblock 4 128 2 " + (phaseTicks % 16 != 0 ? "minecraft:glowstone" : "minecraft:air"));
		}
		if (attacked != null && attacked.hurtTime > 0) {
			hurtObserved++;
			maxTargetDisplacement = Math.max(maxTargetDisplacement,
				Math.hypot(attacked.getX() - attackX, attacked.getZ() - attackZ));
		}
		if (phaseTicks % 10 == 0 && mc.gameMode != null) {
			attacked = null;
			lastTargetFrame = -2;
			if (mc.hitResult instanceof EntityHitResult hit && hit.getEntity() instanceof LivingEntity target) {
				attacked = target;
				attackX = target.getX();
				attackZ = target.getZ();
				attacks++;
				for (int i = 0; i < 8; i++) {
					mc.level.addParticle(ParticleTypes.CRIT, attackX, target.getY() + 1,
						attackZ, Math.cos(i) * .2, .15, Math.sin(i) * .2);
				}
			}
			((AttackInvoker) mc).ephemeraBench$startAttack();
			swings++;
		}
	}

	private static void tickStressParticles(Minecraft mc) {
		if (!spawnStressParticles || mc.level == null) return;
		for (int i = 0; i < 60; i++) {
			double x = -5.0 + (i % 10) * 1.0;
			double y = 130.5 + (i / 20) * 0.6;
			// Half visible in front, half hidden behind the wall at z=10
			double z = (i < 30) ? 5.0 : 13.0;
			mc.level.addParticle(ParticleTypes.FLAME, x, y, z, 0.0, 0.01, 0.0);
		}
	}

	/**
	 * Windows refuses focus to a window started from a background process, so a borderless run can
	 * sit behind the desktop's other windows and measure composition instead of direct
	 * presentation. Keep our own window on top; no other window is touched.
	 */
	private static void raiseBorderlessWindow() {
		if (!BORDERLESS_ENABLED) return;
		long window = Minecraft.getInstance().getWindow().handle();
		WindowOps.onTop(window, true);
		if (!osFocused()) WindowOps.focus(window);
	}

	/** A game that hangs while closing must not leave its last frame on top of the desktop. */
	private static void releaseScreen() {
		if (!BORDERLESS_ENABLED) return;
		long window = Minecraft.getInstance().getWindow().handle();
		WindowOps.onTop(window, false);
		WindowOps.hide(window);
	}

	/** The OS focus state. Minecraft's own flag stays true for a window that never had focus. */
	private static boolean osFocused() {
		return WindowOps.focused(Minecraft.getInstance().getWindow().handle());
	}

	private static void beginMeasure(String sceneName, long now) {
		raiseBorderlessWindow();
		GpuPassTimer.reset();
		SectionProfile.reset();
		focusedAtStart = osFocused();
		unfocusedFrames = 0;
		frameCount = 0;
		renderCount = 0;
		truncatedFrames = 0;
		truncatedRenderFrames = 0;
		lastFrameNs = 0L;
		currentRenderStartNs = 0L;
		sceneMeasureStartNs = now;
		sceneMeasureStartEpochMs = System.currentTimeMillis();
		sceneStartAllocBytes = currentRenderAllocBytes();
		AbSwitch.reset(now, sceneStartAllocBytes);
		sceneStartGcCount = GC.count();
		sceneStartGcTimeMs = GC.timeMs();
		sceneStartCycles = CONCURRENT_GC.count();
		sceneStartCycleMs = CONCURRENT_GC.timeMs();
		Minecraft mcStart = Minecraft.getInstance();
		sceneStartLoadedChunks = mcStart.level != null ? mcStart.level.getChunkSource().getLoadedChunksCount() : 0;
		frameLastGcCount = sceneStartGcCount;
		gcFrameMaxNs = 0L;
		noGcFrameMaxNs = 0L;
		noGcFrameMaxEndNs = 0L;
		gcFrameRenderMaxNs = 0L;
		noGcFrameRenderMaxNs = 0L;
		if (JFR_ENABLED) {
			try {
				activeRecording = new Recording();
				activeRecording.setName("bench-" + sceneName);
				activeRecording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(1));
				activeRecording.enable("jdk.GarbageCollection");
				activeRecording.enable("jdk.GCPhasePause").withoutThreshold();
				// A blocked render thread or a driver call disappears from Java execution samples.
				Duration millisecond = Duration.ofMillis(1);
				activeRecording.enable("jdk.NativeMethodSample").withPeriod(millisecond);
				if (MOTION) {
					for (String event : new String[]{"jdk.ThreadPark", "jdk.JavaMonitorEnter",
							"jdk.JavaMonitorWait", "jdk.ThreadSleep", "jdk.FileRead", "jdk.FileWrite"}) {
						activeRecording.enable(event).withThreshold(millisecond).withStackTrace();
					}
				}
				if (JFR_ALLOC_ENABLED) {
					// Diagnostic only: per-TLAB allocation attribution adds real overhead.
					activeRecording.enable("jdk.ObjectAllocationInNewTLAB").withStackTrace();
				}
				activeRecording.start();
			} catch (Throwable t) {
				LOGGER.warn("Could not start JFR for {}: {}", sceneName, t.getMessage());
				activeRecording = null;
			}
		}
		measuringFrames = true;
	}

	private static void endMeasure(String sceneName, long now, Map<String, Object> extra) {
		measuringFrames = false;
		// End the PresentMon window before stopping or writing the recording.
		long endEpochMs = System.currentTimeMillis();
		if (activeRecording != null) {
			try {
				Files.createDirectories(OUT_DIR);
				Path jfrPath = OUT_DIR.resolve("jfr-" + LABEL + "-" + BACKEND + "-" + sceneName + ".jfr");
				activeRecording.stop();
				activeRecording.dump(jfrPath);
				activeRecording.close();
			} catch (Throwable t) {
				LOGGER.warn("Failed to dump JFR for {}: {}", sceneName, t.getMessage());
			}
			activeRecording = null;
		}

		double elapsedSec = Math.max(0.001, (now - sceneMeasureStartNs) / 1e9);
		long allocDelta = Math.max(0L, currentRenderAllocBytes() - sceneStartAllocBytes);
		double allocMbPerSec = (allocDelta / (1024.0 * 1024.0)) / elapsedSec;
		long gcCount = GC.count() - sceneStartGcCount;
		long gcTimeMs = GC.timeMs() - sceneStartGcTimeMs;
		long cycles = CONCURRENT_GC.count() - sceneStartCycles;
		long cycleMs = CONCURRENT_GC.timeMs() - sceneStartCycleMs;
		double usedHeapMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024.0 * 1024.0);

		int n = frameCount;
		int rn = renderCount;
		if (RAW_FRAMES) {
			try {
				var raw = java.nio.ByteBuffer.allocate(n * Long.BYTES).order(java.nio.ByteOrder.LITTLE_ENDIAN);
				raw.asLongBuffer().put(FRAME_DELTAS, 0, n);
				Files.createDirectories(OUT_DIR);
				Files.write(OUT_DIR.resolve("frames-" + LABEL + "-" + BACKEND + "-" + sceneName + ".bin"), raw.array());
			} catch (Exception e) {
				LOGGER.warn("Failed to write raw frames for {}: {}", sceneName, e.getMessage());
			}
		}
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("samples", n);
		if (truncatedFrames > 0) {
			row.put("samplesTruncated", truncatedFrames);
		}
		if (truncatedRenderFrames > 0) {
			row.put("renderSamplesTruncated", truncatedRenderFrames);
		}
		row.put("osFocusedStart", focusedAtStart);
		row.put("osFocusedEnd", osFocused());
		row.put("unfocusedFrames", unfocusedFrames);
		if (GpuPassTimer.ENABLED) row.put("gpuPassMicros", GpuPassTimer.report());
		if (SectionProfile.ENABLED) row.put("sectionMicros", SectionProfile.report());
		if (AbSwitch.ENABLED) {
			AbSwitch.finish();
			row.put("ab", AbSwitch.report());
		}
		row.put("startEpochMs", sceneMeasureStartEpochMs);
		row.put("endEpochMs", endEpochMs);
		row.put("startRelSec", round3((sceneMeasureStartNs - PROBE_INIT_NS) / 1e9));
		row.put("endRelSec", round3((now - PROBE_INIT_NS) / 1e9));
		if (n > 0) {
			int over1Ms = 0, over2Ms = 0, over4Ms = 0, over8Ms = 0, over16Ms = 0;
			int consecOver2 = 0, maxConsecOver2 = 0;
			for (int i = 0; i < n; i++) {
				long dt = FRAME_DELTAS[i];
				if (dt > 1_000_000L) {
					over1Ms++;
					if (dt > 2_000_000L) {
						over2Ms++;
						if (++consecOver2 > maxConsecOver2) maxConsecOver2 = consecOver2;
						if (dt > 4_000_000L) {
							over4Ms++;
							if (dt > 8_000_000L) {
								over8Ms++;
								if (dt > 16_000_000L) over16Ms++;
							}
						}
					} else {
						consecOver2 = 0;
					}
				} else {
					consecOver2 = 0;
				}
			}
			long[] sorted = Arrays.copyOf(FRAME_DELTAS, n);
			Arrays.sort(sorted);
			long totalNs = 0L;
			long lateThresholdNs = CameraPan.lateThresholdNs(FPS_CAP > 0 ? FPS_CAP : REFRESH_HZ);
			int lateFrames = 0;
			for (int i = 0; i < n; i++) {
				totalNs += sorted[i];
				if (lateThresholdNs > 0L && sorted[i] > lateThresholdNs) {
					lateFrames++;
				}
			}
			double meanMs = (totalNs / (double) n) / 1e6;
			double avgFps = (n * 1e9) / totalNs;
			double medianMs = sorted[Math.min(n - 1, (int) Math.ceil(0.50 * n) - 1)] / 1e6;
			double p95Ms = sorted[Math.min(n - 1, (int) Math.ceil(0.95 * n) - 1)] / 1e6;
			double p99Ms = sorted[Math.min(n - 1, (int) Math.ceil(0.99 * n) - 1)] / 1e6;
			double maxMs = sorted[n - 1] / 1e6;
			double onePctLow = tailFps(sorted, n, 0.01);
			double pointOnePctLow = tailFps(sorted, n, 0.001);

			row.put("avgFps", round2(avgFps));
			row.put("meanMs", round3(meanMs));
			row.put("medianMs", round3(medianMs));
			row.put("p95Ms", round3(p95Ms));
			row.put("p99Ms", round3(p99Ms));
			row.put("maxMs", round3(maxMs));
			row.put("onePercentLowFps", round2(onePctLow));
			row.put("pointOnePercentLowFps", round2(pointOnePctLow));
			row.put("framesOver1Ms", over1Ms);
			row.put("framesOver2Ms", over2Ms);
			row.put("framesOver4Ms", over4Ms);
			row.put("framesOver8Ms", over8Ms);
			row.put("framesOver16Ms", over16Ms);
			row.put("maxConsecutiveOver2Ms", maxConsecOver2);
			if (FPS_CAP > 0 || REFRESH_HZ > 0) {
				row.put("targetFps", FPS_CAP > 0 ? FPS_CAP : REFRESH_HZ);
				row.put("lateFrameCount", lateFrames);
				row.put("lateFramePct", round2((lateFrames * 100.0) / n));
			}
		} else {
			row.put("avgFps", 0.0);
			row.put("meanMs", 0.0);
			row.put("medianMs", 0.0);
			row.put("p95Ms", 0.0);
			row.put("p99Ms", 0.0);
			row.put("maxMs", 0.0);
			row.put("onePercentLowFps", 0.0);
			row.put("pointOnePercentLowFps", 0.0);
		}
		if (rn > 0) {
			long[] rSorted = Arrays.copyOf(RENDER_DURATIONS, rn);
			Arrays.sort(rSorted);
			row.put("renderMedianMs", round3(rSorted[Math.min(rn - 1, (int) Math.ceil(0.50 * rn) - 1)] / 1e6));
			row.put("renderP99Ms", round3(rSorted[Math.min(rn - 1, (int) Math.ceil(0.99 * rn) - 1)] / 1e6));
			row.put("renderMaxMs", round3(rSorted[rn - 1] / 1e6));
		}
		row.put("allocMbPerSec", round2(allocMbPerSec));
		// World-completeness sentinels: a frozen server (missed teleport, choked worldgen) shows
		// up as unchanged loaded-chunk counts and a player position away from the scene target.
		Minecraft mcNow = Minecraft.getInstance();
		row.put("loadedChunksStart", sceneStartLoadedChunks);
		row.put("loadedChunksEnd", mcNow.level != null ? mcNow.level.getChunkSource().getLoadedChunksCount() : 0);
		if (mcNow.player != null) {
			row.put("playerX", round2(mcNow.player.getX()));
			row.put("playerY", round2(mcNow.player.getY()));
			row.put("playerZ", round2(mcNow.player.getZ()));
		}
		row.put("gcFrameMaxMs", round3(gcFrameMaxNs / 1e6));
		row.put("noGcFrameMaxMs", round3(noGcFrameMaxNs / 1e6));
		if (noGcFrameMaxNs > 0L) {
			row.put("noGcFrameMaxEndEpochMs", endEpochMs - Math.round((now - noGcFrameMaxEndNs) / 1e6));
		}
		row.put("gcFrameRenderMaxMs", round3(gcFrameRenderMaxNs / 1e6));
		row.put("noGcFrameRenderMaxMs", round3(noGcFrameRenderMaxNs / 1e6));
		row.put("gcCount", gcCount);
		row.put("gcTimeMs", gcTimeMs);
		row.put("gcBeans", GC.names());
		row.put("concurrentGcBeans", CONCURRENT_GC.names());
		row.put("concurrentGcCount", cycles);
		row.put("concurrentGcTimeMs", cycleMs);
		row.put("usedHeapMb", round2(usedHeapMb));
		if (MOTION) {
			if (COMBAT) {
				row.put("targetPositionPackets", positionPackets);
				row.put("targetMovingSamples", movingSamples);
				row.put("targetRepeatedPositions", repeatedSamples);
				attacked = null;
			}
			row.putAll(CAMERA_PAN.summary(FPS_CAP, !STRESS));
			int motionReference = FPS_CAP > 0 ? FPS_CAP : REFRESH_HZ;
			if (motionReference > 0 && completedIntervals == n && renderCount == n + 1) {
				row.put("lateMotionReferenceHz", motionReference);
				row.put("lateMotion", CAMERA_PAN.lateMotion(motionReference, FRAME_DELTAS, RENDER_DURATIONS, COMPLETION_DELTAS, n));
			}
			row.put("interpolation", CAMERA_PAN.interpolationSummary(COMPLETION_DELTAS, completedIntervals));
			if (!STRESS && REFRESH_HZ > 0 && completedIntervals == n && CAMERA_PAN.matchesFrames(n)) {
				row.put("simulatedRefresh", CAMERA_PAN.sampleRefresh(COMPLETION_DELTAS, REFRESH_HZ));
			}
		}
		if (extra != null) {
			row.putAll(extra);
		}
		SCENE_RESULTS.put(sceneName, row);
		LOGGER.info("[BENCH {} {}] {} -> {} FPS (med {}ms, p99 {}ms, 1%L {}, alloc {} MB/s)",
			LABEL, BACKEND, sceneName, row.get("avgFps"), row.get("medianMs"), row.get("p99Ms"),
			row.get("onePercentLowFps"), row.get("allocMbPerSec"));
	}

	private static void captureScreenshot(Minecraft mc, String name) {
		try {
			Files.createDirectories(OUT_DIR);
			String fileName = "shot-" + LABEL + "-" + BACKEND + "-" + name + ".png";
			Screenshot.grab(OUT_DIR.toFile(), fileName, mc.gameRenderer.mainRenderTarget(), 1, msg -> {});
		} catch (Throwable t) {
			LOGGER.warn("Screenshot failed for {}: {}", name, t.getMessage());
		}
	}

	private static void writeResults(Minecraft mc) {
		try {
			Files.createDirectories(OUT_DIR);
			Map<String, Object> root = new LinkedHashMap<>();
			root.put("label", LABEL);
			root.put("commandFeedbackRequested", false);
			root.put("requestedBackend", BACKEND.toUpperCase());
			root.put("fpsCap", FPS_CAP);
			if (REFRESH_HZ > 0) root.put("refreshHz", REFRESH_HZ);
			root.put("vsync", VSYNC_ENABLED);
			root.put("borderless", BORDERLESS_ENABLED);
			root.put("probeStartEpochMs", PROBE_INIT_EPOCH_MS);
			root.put("loadMillis", LoadTimes.report());
			root.put("garbageCollectors", java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().stream()
				.map(java.lang.management.MemoryManagerMXBean::getName).toList());
			try {
				root.put("deviceInfo", String.valueOf(RenderSystem.getDevice().getDeviceInfo()));
			} catch (Throwable ignored) {}
			List<String> mods = new ArrayList<>();
			FabricLoader.getInstance().getAllMods().forEach(m -> {
				String id = m.getMetadata().getId();
				if (!id.startsWith("fabric-") && !id.equals("java") && !id.equals("mixinextras")) {
					mods.add(id + "@" + m.getMetadata().getVersion().getFriendlyString());
				}
			});
			mods.sort(String::compareTo);
			root.put("mods", mods);
			root.put("scenes", SCENE_RESULTS);
			Path outFile = OUT_DIR.resolve("bench-" + LABEL + "-" + BACKEND + ".json");
			Files.writeString(outFile, GSON.toJson(root) + "\n");
			LOGGER.info("Wrote benchmark results to {}", outFile);
		} catch (Throwable t) {
			LOGGER.error("Failed to write benchmark results", t);
		}
	}

	private static int sparkProfilesSaved(Minecraft mc) {
		int count = 0;
		for (String sub : new String[]{"config/spark", "spark"}) {
			Path dir = mc.gameDirectory.toPath().resolve(sub);
			if (Files.isDirectory(dir)) {
				try (var stream = Files.walk(dir, 3)) {
					count += (int) stream
						.filter(p -> p.getFileName().toString().endsWith(".sparkprofile"))
						.filter(p -> {
							try { return Files.size(p) > 0L; } catch (Exception e) { return false; }
						})
						.count();
				} catch (Exception ignored) {}
			}
		}
		return count;
	}

	private static void setRenderDistance(Minecraft mc, int chunks) {
		mc.options.renderDistance().set(chunks);
		// Changing the option outside the video settings screen leaves the integrated
		// server using the player's old chunk radius until the client sends its options.
		mc.options.broadcastOptions();
	}

	private static void send(Minecraft mc, String cmd) {
		if (mc.getConnection() != null) {
			mc.getConnection().sendCommand(cmd);
		}
	}

	private static void enter(Phase next, long now) {
		phase = next;
		phaseStartNs = now;
		phaseTicks = 0;
	}

	private static long currentRenderAllocBytes() {
		if (THREAD_MX != null && renderThreadId != -1L) {
			return Math.max(0L, THREAD_MX.getThreadAllocatedBytes(renderThreadId));
		}
		return 0L;
	}

	private static final GcCounters GC = new GcCounters(false);
	private static final GcCounters CONCURRENT_GC = new GcCounters(true);

	private static double tailFps(long[] sorted, int n, double frac) {
		int k = Math.max(1, (int) Math.ceil(n * frac));
		long sum = 0L;
		for (int i = n - k; i < n; i++) sum += sorted[i];
		return sum > 0L ? (k * 1e9) / sum : 0.0;
	}

	private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
	private static double round3(double v) { return Math.round(v * 1000.0) / 1000.0; }
}
