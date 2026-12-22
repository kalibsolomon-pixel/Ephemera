package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.ArenaUploads;
import com.ephemera.render.terrain.SectionArena;
import java.util.Arrays;
import java.util.Map;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CompiledSectionMesh.class)
abstract class ArenaSectionMeshMixin implements ArenaUploads.Mesh {
	@Shadow @Final private Map<ChunkSectionLayer, SectionMesh.SectionDraw> draws;
	@Unique private volatile boolean ephemera$closed;
	@Unique private SectionArena.@Nullable Slot ephemera$solid;
	@Unique private SectionArena.@Nullable Slot ephemera$cutout;

	@Unique private final SectionRenderDispatcher.@Nullable RenderSectionBufferSlice[] ephemera$slices =
		new SectionRenderDispatcher.RenderSectionBufferSlice[ChunkSectionLayer.values().length];

	@Override
	public SectionRenderDispatcher.@Nullable RenderSectionBufferSlice ephemera$slice(SectionRenderDispatcher dispatcher, ChunkSectionLayer layer) {
		SectionRenderDispatcher.RenderSectionBufferSlice slice = this.ephemera$slices[layer.ordinal()];
		if (slice == null) {
			slice = this.ephemera$slices[layer.ordinal()] = dispatcher.getRenderSectionSlice((SectionMesh) (Object) this, layer);
		}
		return slice;
	}

	@Override
	public void ephemera$forgetSlices() {
		Arrays.fill(this.ephemera$slices, null);
	}

	@Unique private int ephemera$order;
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
		this.ephemera$order = order;
		this.ephemera$node = node;
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$free(CallbackInfo ci) {
		this.ephemera$closed = true;
		this.ephemera$release();
	}

	@Override
	public void ephemera$release() {
		if (this.ephemera$solid != null) this.ephemera$solid.free();
		if (this.ephemera$cutout != null) this.ephemera$cutout.free();
		this.ephemera$solid = this.ephemera$cutout = null;
	}

	@Override
	public boolean ephemera$closed() {
		return this.ephemera$closed;
	}

	@Override
	public void ephemera$store(ChunkSectionLayer layer, SectionArena.Slot slot) {
		if (layer == ChunkSectionLayer.SOLID) this.ephemera$solid = slot;
		else this.ephemera$cutout = slot;
	}

	@Override
	public SectionArena.@Nullable Slot ephemera$solid() {
		return this.ephemera$solid;
	}

	@Override
	public SectionArena.@Nullable Slot ephemera$cutout() {
		return this.ephemera$cutout;
	}

	@Override
	public boolean ephemera$hasOwnBuffers() {
		int stored = (this.ephemera$solid == null ? 0 : 1) + (this.ephemera$cutout == null ? 0 : 1);
		return this.draws.size() > stored;
	}
}
