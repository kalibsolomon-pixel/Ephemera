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
