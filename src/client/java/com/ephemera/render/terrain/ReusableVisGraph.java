package com.ephemera.render.terrain;

import net.minecraft.client.renderer.chunk.VisGraph;

public interface ReusableVisGraph {
	ThreadLocal<VisGraph> IDLE = new ThreadLocal<>();
	void ephemera$resetGraph();
}
