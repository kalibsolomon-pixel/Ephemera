package com.ephemera.mixin.client.backend;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ByteBufferBuilder.class)
public interface ByteBufferBuilderValidInvoker {
	@Invoker("isValid")
	boolean ephemera$isValid(int generation);

	@Accessor("pointer")
	long ephemera$pointer();
}
