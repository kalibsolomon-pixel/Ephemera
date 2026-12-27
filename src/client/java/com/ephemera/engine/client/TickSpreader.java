package com.ephemera.engine.client;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import org.jspecify.annotations.Nullable;

/**
 * Moves the cosmetic end of a client tick (ambient effects, particles, animated textures) out of the
 * frame that ran the tick, normally into the next one or two frames. The longest
 * frame, felt as a hitch twenty times a second, gets shorter. Input, players, entities, block
 * entities and sounds always stay in the tick itself.
 *
 * <p>Ambient effects spawn particles that the particle tick then picks up, so the two always run
 * together and in that order. Particles are drawn between their last two positions: until their tick
 * has run they are drawn at the end of the previous one ({@link #particlePartial}), which holds them
 * still for one short frame.
 *
 * <p>Whatever is still waiting when the next tick starts runs before it, also when several ticks
 * catch up in one frame. Work of a world that is gone is dropped. Render thread only.
 */
public final class TickSpreader {
	/** Slower than this, two frames get too close to the next tick. */
	static final long MAX_FRAME_NS = 12_000_000L;
	/** Particles stand still for one frame, which only goes unseen when that frame is short. */
	static final long MAX_PARTICLE_FRAME_NS = 3_000_000L;

	private static @Nullable Runnable ambience;
	private static @Nullable Runnable particles;
	private static @Nullable Runnable textures;

	private static boolean particlesSpread;
	private static @Nullable Object owner;
	private static boolean ticked;
	private static boolean lastFrameTicked;
	private static int framesSinceTextures;
	private static long lastFrameNs;
	private static long frameNs = Long.MAX_VALUE;

	private TickSpreader() {}

	/** At the start of every tick. */
	public static void beforeTick(@Nullable Object level) {
		if (textures != null && framesSinceTextures == 2) runTextures();
		finish(level);
		// Particles that waited until this tick run in its frame after all.
		particlesSpread = false;
		owner = level;
		ticked = true;
	}

	/** Completes the last tick's particles now, or drops them if {@code level} is another world. */
	public static void finish(@Nullable Object level) {
		if (level == owner) {
			runParticles();
		} else {
			drop();
		}
	}

	/** Runs in the first frame after the tick, before the {@link #particles} of the same tick. */
	public static void ambience(Runnable work) {
		if (spreads(MAX_PARTICLE_FRAME_NS)) {
			ambience = work;
		} else {
			work.run();
		}
	}

	/** Runs in the first frame after the tick. */
	public static void particles(Runnable work) {
		if (ambience != null || spreads(MAX_PARTICLE_FRAME_NS)) {
			particles = work;
		} else {
			particlesSpread = false;
			work.run();
		}
	}

	/** Runs in the second frame after the tick. Textures belong to no world. */
	public static void textures(Runnable work) {
		runTextures();
		if (spreads(MAX_FRAME_NS)) {
			textures = work;
			framesSinceTextures = -1;
		} else {
			work.run();
		}
	}

	private static boolean spreads(long maxFrameNs) {
		return owner != null && frameNs <= maxFrameNs && EphemeraCommon.config().engineTickSpreading;
	}

	/** Once per frame, after its ticks and before it is drawn. */
	public static void frame(long nowNs, @Nullable Object level) {
		frame(nowNs, level, textures != null && framesSinceTextures == 1
			&& EphemeraPacerRuntime.budget().remainingOptionalNs() == 0L);
	}

	static void frame(long nowNs, @Nullable Object level, boolean budgetSpent) {
		boolean tickFrame = ticked;
		ticked = false;
		// A tick makes its own frame long; the one before it tells how long the next will be. With a
		// tick in every frame there is no short frame to move work into.
		if ((!tickFrame || lastFrameTicked) && lastFrameNs != 0L) {
			frameNs = nowNs - lastFrameNs;
		}
		lastFrameTicked = tickFrame;
		lastFrameNs = nowNs;
		boolean measure = (ambience != null || particles != null || textures != null) && FrameStallDiagnostics.isEnabled();
		long start = measure ? System.nanoTime() : 0L;
		if (!tickFrame || level != owner) {
			finish(level);
		}
		if (textures != null && ++framesSinceTextures >= 2) {
			// At most one extra short frame. Never postpone a tick or its particle updates.
			boolean defer = framesSinceTextures == 2 && budgetSpent && !tickFrame
				&& level != null && level == owner && frameNs > 0L && frameNs <= MAX_PARTICLE_FRAME_NS;
			if (!defer) runTextures();
		}
		if (measure) FrameStallDiagnostics.addSpreadNs(System.nanoTime() - start);
	}

	/** The frame position to draw particles at. */
	public static float particlePartial(float partialTick) {
		return particles != null ? 1f : partialTick;
	}

	/** Whether the last particle tick ran outside the frame of its tick. */
	public static boolean particlesSpread() {
		return particlesSpread;
	}

	private static void drop() {
		ambience = null;
		particles = null;
		owner = null;
	}

	private static void runParticles() {
		Runnable first = ambience;
		Runnable second = particles;
		ambience = null;
		particles = null;
		if (first != null) first.run();
		if (second != null) {
			particlesSpread = true;
			second.run();
		}
	}

	private static void runTextures() {
		Runnable work = textures;
		textures = null;
		if (work != null) work.run();
	}

	static void reset() {
		drop();
		textures = null;
		ticked = false;
		lastFrameTicked = false;
		lastFrameNs = 0L;
		frameNs = Long.MAX_VALUE;
	}
}
