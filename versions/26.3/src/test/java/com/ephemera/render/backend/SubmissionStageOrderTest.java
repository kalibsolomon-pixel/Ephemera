package com.ephemera.render.backend;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives Minecraft's own {@code VulkanQueue.Submission} through the calls the in-place swapchain
 * blit makes, and checks where its command buffer lands relative to the acquire wait.
 */
final class SubmissionStageOrderTest {
	static final String QUEUE = "com.mojang.renderpearl.backend.vulkan.VulkanQueue";
	private static final long ACQUIRE = 11L;
	private static final long PRESENT = 22L;
	private static final long TIMELINE = 33L;
	private static final long TRANSFER = 0x1000L;

	@Test
	void blitWaitsForTheAcquiredImageAndFrameWorkDoesNot() throws Exception {
		VkCommandBuffer frame = commandBuffer();
		VkCommandBuffer blit = commandBuffer();
		Object submission = newSubmission();
		// Frame work, then the order VulkanGpuSurfaceMixin uses: wait, open the blit buffer, signal.
		call(submission, "executeCommands", frame);
		call(submission, "waitSemaphore", ACQUIRE, 0L, TRANSFER);
		call(submission, "executeCommands", blit);
		call(submission, "signalSemaphore", PRESENT, 0L, TRANSFER);
		call(submission, "signalSemaphore", TIMELINE, 3L, TRANSFER);

		List<Stage> stages = stages(submission);
		Stage frameStage = stageOf(stages, frame);
		Stage blitStage = stageOf(stages, blit);
		assertTrue(frameStage.waits.isEmpty(), "frame work must not wait for the swapchain image");
		assertEquals(List.of(ACQUIRE), blitStage.waits, "blit must wait for the acquired image");
		assertTrue(stages.indexOf(frameStage) < stages.indexOf(blitStage));
		assertEquals(List.of(PRESENT, TIMELINE), stages.getLast().signals);
	}

	@Test
	void recordingTheBlitBeforeTheWaitLeavesItUnsynchronized() throws Exception {
		VkCommandBuffer frameAndBlit = commandBuffer();
		Object submission = newSubmission();
		// The old order: blit recorded into the frame buffer, wait added afterwards.
		call(submission, "executeCommands", frameAndBlit);
		call(submission, "waitSemaphore", ACQUIRE, 0L, TRANSFER);
		call(submission, "signalSemaphore", PRESENT, 0L, TRANSFER);
		List<Stage> stages = stages(submission);
		assertTrue(stageOf(stages, frameAndBlit).waits.isEmpty());
		assertTrue(stages.getLast().commandBuffers.isEmpty(), "the wait guards no command buffer");
	}

	record Stage(List<Long> waits, List<Object> commandBuffers, List<Long> signals) {}

	static VkCommandBuffer commandBuffer() throws Exception {
		Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
		f.setAccessible(true);
		Object unsafe = f.get(null);
		Method allocate = unsafe.getClass().getMethod("allocateInstance", Class.class);
		return (VkCommandBuffer) allocate.invoke(unsafe, VkCommandBuffer.class);
	}

	static Object newSubmission() throws Exception {
		Class<?> queueType = Class.forName(QUEUE);
		Object queue = queueType.getConstructor(VkQueue.class, int.class).newInstance(null, 0);
		Constructor<?> ctor = Class.forName(QUEUE + "$Submission").getDeclaredConstructor(queueType);
		ctor.setAccessible(true);
		return ctor.newInstance(queue);
	}

	static void call(Object submission, String name, Object... args) throws Exception {
		for (Method m : submission.getClass().getDeclaredMethods()) {
			if (m.getName().equals(name) && m.getParameterCount() == args.length) {
				m.setAccessible(true);
				m.invoke(submission, args);
				return;
			}
		}
		throw new NoSuchMethodException(name);
	}

	static List<Stage> stages(Object submission) throws Exception {
		Field f = submission.getClass().getDeclaredField("stages");
		f.setAccessible(true);
		List<Stage> out = new ArrayList<>();
		for (Object stage : (List<?>) f.get(submission)) {
			out.add(new Stage(semaphores(stage, "waits"), new ArrayList<>(list(stage, "commandBuffers")),
				semaphores(stage, "signals")));
		}
		return out;
	}

	private static List<?> list(Object stage, String name) throws Exception {
		Method m = stage.getClass().getDeclaredMethod(name);
		m.setAccessible(true);
		return (List<?>) m.invoke(stage);
	}

	private static List<Long> semaphores(Object stage, String name) throws Exception {
		List<Long> out = new ArrayList<>();
		for (Object op : list(stage, name)) {
			Method m = op.getClass().getDeclaredMethod("vkSemaphore");
			m.setAccessible(true);
			out.add((Long) m.invoke(op));
		}
		return out;
	}

	static Stage stageOf(List<Stage> stages, Object commandBuffer) {
		for (Stage stage : stages) {
			for (Object cb : stage.commandBuffers) {
				if (cb == commandBuffer) return stage;
			}
		}
		throw new AssertionError("command buffer not submitted");
	}
}
