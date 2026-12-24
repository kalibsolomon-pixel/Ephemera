package com.ephemera.render.backend;

import com.mojang.blaze3d.opengl.GlStateManager;
import java.util.Arrays;
import org.lwjgl.opengl.GL33C;

import static org.lwjgl.opengl.GL30C.GL_COLOR_ATTACHMENT0;
import static org.lwjgl.opengl.GL31C.GL_UNIFORM_BUFFER;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER;

/**
 * Render-thread GL state. Callers gate cached dispatch with {@link DispatchSettings#glDispatch()}.
 *
 * <p>Every vanilla bind of a cached binding goes through {@code GlStateManager} or a wrapped call,
 * so uploads, copies, clears and blits keep the cache coherent and never invalidate it. Full
 * invalidation is kept at the boundaries where foreign raw-GL code can run (encoder init, each
 * render pass, frame submit, dispatch toggles): vanilla re-issues all of these binds per draw, so
 * mods may legitimately leave them changed. {@link #invalidateAll()} only touches the slots that
 * were populated since the last reset, so back-to-back boundaries cost a few stores.
 */
public final class GlStateCache {
	private static final int UNKNOWN = -1;
	private static final int[] boundSamplers = new int[32];
	private static final int[] uniformHandles = new int[32];
	private static final long[] uniformOffsets = new long[32];
	private static final long[] uniformLengths = new long[32];
	private static final int[][] DRAW_BUFFERS = new int[9][];
	private static int boundDrawIndirectBuffer;
	private static int boundVertexArray = UNKNOWN;
	private static int elementArrayVao = UNKNOWN;
	private static int elementArrayBuffer = UNKNOWN;
	private static boolean scissorKnown;
	private static int scissorX;
	private static int scissorY;
	private static int scissorWidth;
	private static int scissorHeight;
	private static int polygonFace;
	private static int polygonMode;
	private static int vaoCacheGeneration = 1;
	private static int stateRevision = 1;
	// Units / bindings holding a known value since the last invalidateAll (bit i = slot i).
	private static int knownSamplerUnits;
	private static int knownUniformBindings;
	// Set when a per-VAO cache read the generation; a bump is pointless until one has.
	private static boolean generationObserved;

	static {
		Arrays.fill(boundSamplers, UNKNOWN);
		Arrays.fill(uniformHandles, UNKNOWN);
		Arrays.fill(uniformOffsets, UNKNOWN);
		Arrays.fill(uniformLengths, UNKNOWN);
		invalidateAll();
		for (int count = 0; count < DRAW_BUFFERS.length; count++) {
			int[] attachments = new int[count];
			for (int i = 0; i < count; i++) {
				attachments[i] = GL_COLOR_ATTACHMENT0 + i;
			}
			DRAW_BUFFERS[count] = attachments;
		}
	}

	private GlStateCache() {}

	public interface RenderPassState {
		int ephemera$colorAttachmentCount();

		void ephemera$applyScissor();

		default boolean ephemera$isCleanForSetup(Object expectedPipeline) {
			return false;
		}

		default Object ephemera$currentPipeline() {
			return null;
		}

		default void ephemera$markScissorClean() {}

		default boolean ephemera$hasAnyDirtyUniforms() {
			return true;
		}
	}

	public static void bindSampler(int unit, int samplerId) {
		if (unit < 0 || unit >= boundSamplers.length) {
			GL33C.glBindSampler(unit, samplerId);
		} else if (boundSamplers[unit] != samplerId) {
			GL33C.glBindSampler(unit, samplerId);
			boundSamplers[unit] = samplerId;
			knownSamplerUnits |= 1 << unit;
		}
	}

	public static void onSamplerDeleted(int samplerId) {
		stateRevision++;
		for (int unit = 0; unit < boundSamplers.length; unit++) {
			if (boundSamplers[unit] == samplerId) {
				boundSamplers[unit] = UNKNOWN;
			}
		}
	}

	public static void bindUniformBufferRange(int binding, int handle, long offset, long length) {
		if (binding < 0 || binding >= uniformHandles.length) {
			GL33C.glBindBufferRange(GL_UNIFORM_BUFFER, binding, handle, offset, length);
		} else if (uniformHandles[binding] != handle || uniformOffsets[binding] != offset
				|| uniformLengths[binding] != length) {
			GL33C.glBindBufferRange(GL_UNIFORM_BUFFER, binding, handle, offset, length);
			uniformHandles[binding] = handle;
			uniformOffsets[binding] = offset;
			uniformLengths[binding] = length;
			knownUniformBindings |= 1 << binding;
		}
	}

	public static void onBufferDeleted(int handle) {
		stateRevision++;
		for (int binding = 0; binding < uniformHandles.length; binding++) {
			if (uniformHandles[binding] == handle) {
				uniformHandles[binding] = UNKNOWN;
			}
		}
		if (boundDrawIndirectBuffer == handle) {
			invalidateDrawIndirect();
		}
		if (elementArrayBuffer == handle) {
			elementArrayVao = UNKNOWN;
			elementArrayBuffer = UNKNOWN;
		}
	}

	/** Records a raw vertex-array bind from any caller so VAO-skip decisions stay coherent. */
	public static void recordVertexArrayBind(int vaoId) {
		if (boundVertexArray != vaoId) {
			boundVertexArray = vaoId;
			// GL_ELEMENT_ARRAY_BUFFER binding is VAO state: a different VAO invalidates it.
			elementArrayVao = UNKNOWN;
			elementArrayBuffer = UNKNOWN;
		}
	}

	/** True when the given VAO is already the bound one (per-draw redundant binds can be skipped). */
	public static boolean isVertexArrayBound(int vaoId) {
		return boundVertexArray == vaoId;
	}

	/** Records a raw element-array bind so per-draw skips stay coherent with any caller. */
	public static void recordElementArrayBufferBind(int eabId) {
		elementArrayVao = boundVertexArray;
		elementArrayBuffer = eabId;
	}

	/** True when this element buffer is already bound on the currently bound VAO. */
	public static boolean isElementArrayBufferBound(int eabId) {
		return elementArrayVao == boundVertexArray && elementArrayBuffer == eabId;
	}

	public static void invalidateUniformBinding(int binding) {
		if (binding >= 0 && binding < uniformHandles.length) {
			uniformHandles[binding] = UNKNOWN;
		}
	}

	public static void bindDrawIndirectBuffer(int handle) {
		if (boundDrawIndirectBuffer != handle) {
			GlStateManager._glBindBuffer(GL_DRAW_INDIRECT_BUFFER, handle);
		}
		boundDrawIndirectBuffer = handle;
	}

	/** Records a raw draw-indirect bind (also fired by {@code bindDrawIndirectBuffer}'s vanilla call). */
	public static void recordDrawIndirectBufferBind(int handle) {
		boundDrawIndirectBuffer = handle;
	}

	public static void invalidateDrawIndirect() {
		boundDrawIndirectBuffer = UNKNOWN;
	}

	public static boolean recordScissorBox(int x, int y, int width, int height) {
		if (scissorKnown && scissorX == x && scissorY == y && scissorWidth == width && scissorHeight == height) {
			return false;
		}
		scissorKnown = true;
		scissorX = x;
		scissorY = y;
		scissorWidth = width;
		scissorHeight = height;
		return true;
	}

	public static void invalidateScissorBox() {
		scissorKnown = false;
	}

	public static boolean recordPolygonMode(int face, int mode) {
		if (polygonFace == face && polygonMode == mode) {
			return false;
		}
		polygonFace = face;
		polygonMode = mode;
		return true;
	}

	public static void invalidatePolygonMode() {
		polygonFace = UNKNOWN;
		polygonMode = UNKNOWN;
	}

	public static int vaoCacheGeneration() {
		generationObserved = true;
		return vaoCacheGeneration;
	}

	public static int stateRevision() {
		return stateRevision;
	}

	public static void invalidateAll() {
		stateRevision++;
		for (int units = knownSamplerUnits; units != 0; units &= units - 1) {
			boundSamplers[Integer.numberOfTrailingZeros(units)] = UNKNOWN;
		}
		knownSamplerUnits = 0;
		for (int bindings = knownUniformBindings; bindings != 0; bindings &= bindings - 1) {
			int binding = Integer.numberOfTrailingZeros(bindings);
			uniformHandles[binding] = UNKNOWN;
			uniformOffsets[binding] = UNKNOWN;
			uniformLengths[binding] = UNKNOWN;
		}
		knownUniformBindings = 0;
		invalidateDrawIndirect();
		boundVertexArray = UNKNOWN;
		elementArrayVao = UNKNOWN;
		elementArrayBuffer = UNKNOWN;
		invalidateScissorBox();
		invalidatePolygonMode();
		// Caches stamped with an older generation already reset on their next bind.
		if (generationObserved) {
			generationObserved = false;
			vaoCacheGeneration++;
		}
	}

	/** Returns the shared, read-only attachment list, or null outside the cached range. */
	public static int[] drawBuffers(int count) {
		return count >= 0 && count < DRAW_BUFFERS.length ? DRAW_BUFFERS[count] : null;
	}
}
