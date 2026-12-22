package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.ArenaUploads;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(SectionRenderDispatcher.RenderSection.CompileTask.class)
abstract class ArenaTaskOrderMixin implements ArenaUploads.Ordered {
	@Unique private volatile int ephemera$order;
	@Unique private long ephemera$node;

	@Override
	public int ephemera$order() {
		return this.ephemera$order;
	}

	@Override
	public long ephemera$node() {
		return this.ephemera$node;
	}

	@Override
	public void ephemera$order(int order, long node) {
		this.ephemera$node = node;
		this.ephemera$order = order;
	}
}
