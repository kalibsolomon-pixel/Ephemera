package com.ephemera.render.backend;

import com.ephemera.EphemeraClient;
import com.ephemera.EphemeraCommon;
import com.ephemera.api.EphemeraApi;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderSystem;

public final class DispatchSettings {
	private static volatile boolean glDispatchInitialized;
	private static volatile boolean glDispatchLatched;
	private static volatile long glDispatchApiGen = Long.MIN_VALUE;
	private static volatile long glDispatchHookGen = Long.MIN_VALUE;

	private DispatchSettings() {}

	public interface GlUniformState {
		boolean ephemera$hasDirtyUniforms(long uniformBufferMask);
	}

	/**
	 * Render-thread OpenGL dispatch-cache check (refreshed live at {@code GlCommandEncoder.<init>},
	 * {@code createRenderPass}, and {@code submit}, and immediately invalidated whenever either the
	 * registered {@link EphemeraApi.Service} or shader hooks change). Off-thread callers always
	 * bypass render-thread state caches.
	 */
	public static boolean glDispatch() {
		if (!RenderSystem.isOnRenderThread()) {
			return false;
		}
		EphemeraApi.Registration apiReg = EphemeraApi.currentRegistration();
		EphemeraClient.ShaderHookSnapshot hookSnap = EphemeraClient.currentShaderHookSnapshot();
		if (!glDispatchInitialized || glDispatchApiGen != apiReg.generation() || glDispatchHookGen != hookSnap.generation()) {
			return refreshGlDispatch();
		}
		return glDispatchLatched;
	}

	public static boolean refreshGlDispatch() {
		if (!RenderSystem.isOnRenderThread()) {
			return false;
		}
		EphemeraApi.Registration apiReg = EphemeraApi.currentRegistration();
		EphemeraClient.ShaderHookSnapshot hookSnap = EphemeraClient.currentShaderHookSnapshot();
		boolean active = EphemeraCommon.config().backendGlDispatchCache
			&& !EphemeraClient.isExternalShaderPackActiveLive(apiReg, hookSnap);
		long apiGen = apiReg.generation();
		long hookGen = hookSnap.generation();
		if (glDispatchInitialized && glDispatchLatched == active && glDispatchApiGen == apiGen && glDispatchHookGen == hookGen) {
			return active;
		}
		glDispatchLatched = active;
		glDispatchApiGen = apiGen;
		glDispatchHookGen = hookGen;
		glDispatchInitialized = true;
		return active;
	}

	/** Live check respecting the registered {@code EphemeraApi.Service} and live Iris state. */
	public static boolean externalShaderPack() {
		return EphemeraClient.isExternalShaderPackActiveLive();
	}

	public static boolean sameSlice(GpuBufferSlice previous, GpuBufferSlice next) {
		return previous != null && next != null
			&& sameSlice(previous, next.buffer(), next.offset(), next.length());
	}

	public static boolean sameSlice(GpuBufferSlice previous, GpuBuffer buffer, long offset, long length) {
		return previous != null && previous.buffer() == buffer
			&& previous.offset() == offset && previous.length() == length;
	}
}
