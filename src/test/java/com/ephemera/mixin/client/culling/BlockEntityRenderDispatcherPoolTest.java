package com.ephemera.mixin.client.culling;

import it.unimi.dsi.fastutil.objects.Reference2ByteOpenHashMap;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Proxy;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import static org.junit.jupiter.api.Assertions.*;

final class BlockEntityRenderDispatcherPoolTest {
	@Test
	@SuppressWarnings("unchecked")
	void reloadClearsTheRendererTableAndLastResolvedSlot() throws Throwable {
		var dispatcher = new BlockEntityRenderDispatcherPoolMixin() {};
		var type = BlockEntityRenderDispatcherPoolMixin.class;
		var lookup = MethodHandles.privateLookupIn(type, MethodHandles.lookup());
		var last = lookup.findVarHandle(type, "ephemera$lastRenderer", BlockEntityRenderer.class);
		var slot = lookup.findVarHandle(type, "ephemera$lastSlot", byte.class);
		var slots = (Reference2ByteOpenHashMap<BlockEntityRenderer<?, ?>>) lookup.findVarHandle(type,
			"ephemera$slots", Reference2ByteOpenHashMap.class).get(dispatcher);
		var renderer = (BlockEntityRenderer<?, ?>) Proxy.newProxyInstance(type.getClassLoader(),
			new Class<?>[]{BlockEntityRenderer.class}, (proxy, method, args) -> null);
		assertEquals(-1, (byte) slot.get(dispatcher));
		last.set(dispatcher, renderer);
		slot.set(dispatcher, (byte) 1);
		slots.put(renderer, (byte) 1);
		lookup.findVirtual(type, "ephemera$clearRendererSlots", MethodType.methodType(void.class, CallbackInfo.class))
			.invoke(dispatcher, (CallbackInfo) null);
		assertNull(last.get(dispatcher));
		assertEquals(-1, (byte) slot.get(dispatcher));
		assertTrue(slots.isEmpty());
	}
}
