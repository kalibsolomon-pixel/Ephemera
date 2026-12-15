package com.ephemera.engine.common;

/**
 * Implemented by {@code ClientboundLightUpdatePacketData} so {@code ClientPacketListener} can
 * transfer exclusive ownership of freshly decoded or local-singleplayer light nibble {@code byte[]}
 * buffers directly into {@code DataLayer} without cloning 2 KB per section on the render thread
 * (~13.9 MB/6 s saved during chunk/light streaming).
 */
public interface LightPacketOwnership {
	/**
	 * Attempts to claim exclusive, one-shot ownership of this packet's section {@code byte[]} arrays.
	 *
	 * @param allowLocalServerPacket {@code true} only when no published LAN peers can share a
	 *                               server-constructed packet instance
	 * @return {@code true} if the caller now exclusively owns the arrays and may skip {@code clone()}
	 */
	boolean ephemera$claimByteOwnership(boolean allowLocalServerPacket);
}
