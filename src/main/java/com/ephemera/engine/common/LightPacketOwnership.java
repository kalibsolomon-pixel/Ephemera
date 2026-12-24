package com.ephemera.engine.common;

/**
 * Implemented by {@code ClientboundLightUpdatePacketData} so {@code ClientPacketListener} can
 * transfer exclusive ownership of freshly decoded or private-singleplayer light nibble {@code byte[]}
 * buffers directly into {@code DataLayer} without cloning 2 KB per section on the render thread
 * (~13.9 MB/6 s saved during chunk/light streaming).
 */
public interface LightPacketOwnership {
	/**
	 * Attempts to claim exclusive, one-shot ownership of this packet's section {@code byte[]} arrays.
	 *
	 * @param allowNetworkDecoded    {@code true} only on a non-memory network connection with no
	 *                               replay recorder retaining packet references
	 * @param allowLocalServerPacket {@code true} only on a private, unpublished singleplayer memory
	 *                               connection where no LAN peers or replay recorder share the packet
	 * @return {@code true} if the caller now exclusively owns the arrays and may skip {@code clone()}
	 */
	boolean ephemera$claimByteOwnership(boolean allowNetworkDecoded, boolean allowLocalServerPacket);
}
