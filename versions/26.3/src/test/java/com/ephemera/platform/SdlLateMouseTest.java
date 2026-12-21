package com.ephemera.platform;

import org.junit.jupiter.api.Test;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.system.MemoryStack;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.sdl.SDLEvents.*;
import static org.lwjgl.sdl.SDLInit.*;

final class SdlLateMouseTest {
	@Test
	void queuedClickReleasesAnyFractionBeforeTheNextTick() {
		assertTrue(SDL_InitSubSystem(SDL_INIT_EVENTS));
		try (var stack = MemoryStack.stackPush()) {
			SdlMouseInput.sample(true, null, 0, 0);
			var event = SDL_Event.calloc(stack).type(SDL_EVENT_MOUSE_MOTION);
			for (int i = 1; i <= 32; i++) {
				event.motion().timestamp(i * 1_000_000L).which(1).xrel(0.5f);
				assertTrue(SDL_PushEvent(event));
			}
			assertTrue(SDL_PushEvent(event.type(SDL_EVENT_MOUSE_BUTTON_DOWN)));
			SdlLateMouse.poll(e -> {
				SdlMouseInput.begin(e);
				SdlMouseInput.accept(e.motion().xrel(), 0);
				SdlMouseInput.end();
			});
			assertEquals(0, SdlMouseInput.sample(true, null, 32_250_000, 0).correctionX());
			assertTrue(SDL_HasEvent(SDL_EVENT_MOUSE_BUTTON_DOWN));
		} finally {
			SdlMouseInput.reset();
			SDL_QuitSubSystem(SDL_INIT_EVENTS);
		}
	}

	@Test
	void latePollKeepsAFullEightKhzFrameTogetherWithoutOvertakingAClick() {
		assertTrue(SDL_InitSubSystem(SDL_INIT_EVENTS));
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack);
			var received = new ArrayList<Float>();
			for (int i = 0; i < 56; i++) {
				event.type(SDL_EVENT_MOUSE_MOTION).motion().xrel(i < 35 ? 2 : -3);
				assertTrue(SDL_PushEvent(event));
			}
			assertTrue(SDL_PushEvent(event.type(SDL_EVENT_MOUSE_BUTTON_DOWN)));
			assertTrue(SDL_PushEvent(event.type(SDL_EVENT_MOUSE_MOTION)));
			SdlLateMouse.poll(e -> received.add(e.motion().xrel()));
			assertEquals(56, received.size());
			assertEquals(2f, received.get(34));
			assertEquals(-3f, received.get(35));
			SdlLateMouse.poll(e -> fail("motion overtook a button event"));
		} finally {
			SDL_QuitSubSystem(SDL_INIT_EVENTS);
		}
	}

	@Test
	void fullSixtyHzFrameDrainsAcrossBatchesButNeverPastAClick() {
		assertTrue(SDL_InitSubSystem(SDL_INIT_EVENTS));
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack).type(SDL_EVENT_MOUSE_MOTION);
			for (int i = 0; i < 134; i++) {
				event.motion().xrel(i);
				assertTrue(SDL_PushEvent(event));
			}
			assertTrue(SDL_PushEvent(event.type(SDL_EVENT_MOUSE_BUTTON_DOWN)));
			assertTrue(SDL_PushEvent(event.type(SDL_EVENT_MOUSE_MOTION)));
			var received = new ArrayList<Float>();
			SdlLateMouse.poll(e -> received.add(e.motion().xrel()));
			assertEquals(134, received.size());
			for (int i = 0; i < received.size(); i++) assertEquals((float) i, received.get(i));
			SdlLateMouse.poll(e -> fail("motion overtook a button event"));
		} finally {
			SDL_QuitSubSystem(SDL_INIT_EVENTS);
		}
	}

	@Test
	void lateDrainIsBoundedAfterAStall() {
		assertTrue(SDL_InitSubSystem(SDL_INIT_EVENTS));
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack).type(SDL_EVENT_MOUSE_MOTION);
			int limit = SdlLateMouse.BATCH_SIZE * SdlLateMouse.MAX_BATCHES;
			for (int i = 0; i <= limit; i++) assertTrue(SDL_PushEvent(event));
			int[] received = {0};
			SdlLateMouse.poll(e -> received[0]++);
			assertEquals(limit, received[0]);
			SdlLateMouse.poll(e -> received[0]++);
			assertEquals(limit + 1, received[0]);
		} finally {
			SDL_QuitSubSystem(SDL_INIT_EVENTS);
		}
	}

	@Test
	void motionPassesARepeatWithoutDispatchingKeysOrCrossingAClick() {
		assertTrue(SDL_InitSubSystem(SDL_INIT_EVENTS));
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack).type(SDL_EVENT_MOUSE_MOTION);
			SdlMouseInput.sample(true, null, 0, 0);
			for (int i = 1; i <= 20; i++) {
				event.motion().timestamp(i * 1_000_000L).which(1);
				SdlMouseInput.begin(event);
				SdlMouseInput.accept(1, 0);
				SdlMouseInput.end();
			}
			var key = SDL_Event.calloc(stack).type(SDL_EVENT_KEY_DOWN);
			key.key().repeat(true);
			assertTrue(SDL_PushEvent(key));
			assertTrue(SDL_PushEvent(event));
			var dispatched = new ArrayList<Integer>();
			SdlLateMouse.poll(e -> dispatched.add(e.type()));
			assertEquals(List.of(SDL_EVENT_MOUSE_MOTION), dispatched);
			assertEquals(-0.75, SdlMouseInput.sample(true, null, 20_250_000, 0).correctionX());
			assertTrue(SDL_HasEvent(SDL_EVENT_KEY_DOWN));
			assertFalse(SDL_HasEvent(SDL_EVENT_MOUSE_MOTION));
			assertTrue(SDL_PushEvent(key));
			assertTrue(SDL_PushEvent(key.type(SDL_EVENT_MOUSE_BUTTON_DOWN)));
			assertTrue(SDL_PushEvent(event));
			SdlLateMouse.poll(e -> fail("motion overtook a click"));
			assertTrue(SDL_HasEvent(SDL_EVENT_KEY_DOWN));
			assertTrue(SDL_HasEvent(SDL_EVENT_MOUSE_BUTTON_DOWN));
			assertEquals(0.75, SdlMouseInput.sample(true, null, 20_500_000, 0).correctionX());
		} finally {
			SdlMouseInput.reset();
			SDL_QuitSubSystem(SDL_INIT_EVENTS);
		}
	}

	@Test
	void noisyControllerDoesNotFlushTheHeldFractionAndRealKeysRemainQueued() {
		assertTrue(SDL_InitSubSystem(SDL_INIT_EVENTS));
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack).type(SDL_EVENT_MOUSE_MOTION);
			SdlMouseInput.sample(true, null, 0, 0);
			for (int i = 1; i <= 20; i++) {
				event.motion().timestamp(i * 1_000_000L).which(1);
				SdlMouseInput.begin(event);
				SdlMouseInput.accept(1, 0);
				SdlMouseInput.end();
			}
			assertTrue(SDL_PushEvent(event.type(SDL_EVENT_GAMEPAD_AXIS_MOTION)));
			assertTrue(SDL_PushEvent(event.type(SDL_EVENT_MOUSE_MOTION)));
			SdlLateMouse.poll(e -> assertEquals(SDL_EVENT_MOUSE_MOTION, e.type()));
			assertTrue(SDL_HasEvent(SDL_EVENT_GAMEPAD_AXIS_MOTION));
			assertFalse(SDL_HasEvent(SDL_EVENT_MOUSE_MOTION));
			assertEquals(-0.75, SdlMouseInput.sample(true, null, 20_250_000, 0).correctionX());
			SDL_FlushEvent(SDL_EVENT_GAMEPAD_AXIS_MOTION);
			event.type(SDL_EVENT_KEY_DOWN).key().repeat(false);
			assertTrue(SDL_PushEvent(event));
			assertTrue(SDL_PushEvent(event.type(SDL_EVENT_MOUSE_MOTION)));
			SdlLateMouse.poll(e -> fail());
			assertTrue(SDL_HasEvent(SDL_EVENT_KEY_DOWN));
			assertTrue(SDL_HasEvent(SDL_EVENT_MOUSE_MOTION));
			assertEquals(0.75, SdlMouseInput.sample(true, null, 20_500_000, 0).correctionX());
		} finally {
			SdlMouseInput.reset();
			SDL_QuitSubSystem(SDL_INIT_EVENTS);
		}
	}

	@Test
	void directAimLeavesRepeatsQueuedAndStopsAtEscape() {
		assertTrue(SDL_InitSubSystem(SDL_INIT_EVENTS));
		try (var stack = MemoryStack.stackPush()) {
			var key = SDL_Event.calloc(stack).type(SDL_EVENT_KEY_DOWN);
			key.key().repeat(true);
			var move = SDL_Event.calloc(stack).type(SDL_EVENT_MOUSE_MOTION);
			assertTrue(SDL_PushEvent(key));
			assertTrue(SDL_PushEvent(move));
			SdlLateMouse.poll(e -> assertEquals(SDL_EVENT_MOUSE_MOTION, e.type()));
			assertTrue(SDL_HasEvent(SDL_EVENT_KEY_DOWN));
			assertFalse(SDL_HasEvent(SDL_EVENT_MOUSE_MOTION));
			key.key().key(org.lwjgl.sdl.SDLKeycode.SDLK_ESCAPE);
			assertTrue(SDL_PushEvent(key));
			assertTrue(SDL_PushEvent(move));
			SdlLateMouse.poll(e -> fail("motion crossed Escape"));
			assertTrue(SDL_HasEvent(SDL_EVENT_MOUSE_MOTION));
		} finally {
			SDL_QuitSubSystem(SDL_INIT_EVENTS);
		}
	}

	@Test
	void fullPeekEndingWithRepeatStillFindsTheFollowingClick() {
		assertTrue(SDL_InitSubSystem(SDL_INIT_EVENTS));
		try (var stack = MemoryStack.stackPush()) {
			SdlMouseInput.sample(true, null, 0, 0);
			var move = SDL_Event.calloc(stack).type(SDL_EVENT_MOUSE_MOTION);
			int n = SdlLateMouse.BATCH_SIZE - 1;
			for (int i = 1; i <= n; i++) {
				move.motion().timestamp(i * 1_000_000L).which(1);
				assertTrue(SDL_PushEvent(move));
			}
			var key = SDL_Event.calloc(stack).type(SDL_EVENT_KEY_DOWN);
			key.key().repeat(true);
			assertTrue(SDL_PushEvent(key));
			assertTrue(SDL_PushEvent(key.type(SDL_EVENT_MOUSE_BUTTON_DOWN)));
			assertTrue(SDL_PushEvent(move));
			int[] read = {0};
			SdlLateMouse.poll(e -> {
				read[0]++;
				SdlMouseInput.begin(e);
				SdlMouseInput.accept(1, 0);
				SdlMouseInput.end();
			});
			assertEquals(n, read[0]);
			assertEquals(0, SdlMouseInput.sample(true, null, n * 1_000_000L + 250_000, 0).correctionX());
			assertTrue(SDL_HasEvent(SDL_EVENT_MOUSE_BUTTON_DOWN));
			assertTrue(SDL_HasEvent(SDL_EVENT_MOUSE_MOTION));
		} finally {
			SdlMouseInput.reset();
			SDL_QuitSubSystem(SDL_INIT_EVENTS);
		}
	}

	@Test
	void consecutiveFramesDispatchFreshMovementExactlyOnce() {
		assertTrue(SDL_InitSubSystem(SDL_INIT_EVENTS));
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack).type(SDL_EVENT_MOUSE_MOTION);
			var received = new ArrayList<Float>();
			for (int frame = 1; frame <= 24; frame++) {
				event.motion().xrel(frame);
				assertTrue(SDL_PushEvent(event));
				SdlLateMouse.poll(e -> received.add(e.motion().xrel()));
				assertEquals(List.of((float) frame), received);
				received.clear();
				SdlLateMouse.poll(e -> fail("Repeated motion on an empty queue"));
			}
		} finally {
			SDL_QuitSubSystem(SDL_INIT_EVENTS);
		}
	}

	@Test
	void drainsOnlyMotionBeforeTheFirstNonMotionEvent() {
		assertTrue(SDL_InitSubSystem(SDL_INIT_EVENTS));
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack);
			var batch = SDL_Event.malloc(8, stack);
			for (int barrier : new int[]{SDL_EVENT_MOUSE_BUTTON_DOWN, SDL_EVENT_KEY_DOWN,
					SDL_EVENT_WINDOW_FOCUS_LOST, SDL_EVENT_MOUSE_WHEEL}) {
				event.type(SDL_EVENT_MOUSE_MOTION).motion().xrel(4).yrel(-2);
				assertTrue(SDL_PushEvent(event));
				event.motion().xrel(7);
				assertTrue(SDL_PushEvent(event));
				assertTrue(SDL_PushEvent(event.type(barrier)));
				assertTrue(SDL_PushEvent(event.type(SDL_EVENT_MOUSE_MOTION)));
				assertEquals(2, SdlLateMouse.readMotion(batch));
				assertEquals(4f, batch.get(0).motion().xrel());
				assertEquals(7f, batch.get(1).motion().xrel());
				assertEquals(-2f, batch.get(1).motion().yrel());
				assertEquals(0, SdlLateMouse.readMotion(batch));
				assertEquals(2, SDL_PeepEvents(batch, SDL_GETEVENT, SDL_EVENT_FIRST, SDL_EVENT_LAST));
				assertEquals(barrier, batch.get(0).type());
				assertEquals(SDL_EVENT_MOUSE_MOTION, batch.get(1).type());
			}
			for (int i = 0; i < 10; i++) assertTrue(SDL_PushEvent(event));
			assertEquals(8, SdlLateMouse.readMotion(batch));
			assertEquals(2, SdlLateMouse.readMotion(batch));
			assertEquals(0, SdlLateMouse.readMotion(batch));
		} finally {
			SDL_QuitSubSystem(SDL_INIT_EVENTS);
		}
	}
}
