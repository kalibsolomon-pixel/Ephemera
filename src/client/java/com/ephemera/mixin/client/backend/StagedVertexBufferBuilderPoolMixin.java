package com.ephemera.mixin.client.backend;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.backend.BufferBuilderDirectFinishAccess;
import com.ephemera.render.backend.StagedDrawDirectAppend;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.util.Arrays;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Reuses finished {@link BufferBuilder}s across the draws of one {@link StagedVertexBuffer}
 * instead of allocating a builder plus its {@code VertexFormatElement[]} for every
 * {@code getVertexBuilder} draw switch (JFR: ~54 MB + ~44.5 MB per 10 s on the render thread).
 *
 * <p>In MC 26.2 and 26.3 a builder's {@code buffer} is always this instance's final
 * {@code stagingBuffer}, and its topology, format and every derived field (including Ephemera's
 * fast-write layout) are fixed by the constructor, so a builder parked under the identical
 * (topology, format) pair needs only the four fields a build changes put back to their
 * constructor values. Builders are parked only at the {@code lastVertexBuilder = null} store in
 * {@code finishLastVertexBuilder}, reached after {@code build()} (which clears {@code building})
 * and {@code Draw.append} return normally; anything still holding the old builder would already
 * get vanilla's "Not building!" error. The pool is instance-local, like vanilla's
 * {@code lastVertexBuilder}, so it adds no cross-thread sharing.
 *
 * <p>Topology and format are taken as {@code Object} and compared by identity, and misses
 * construct through a {@link MethodHandle}, because 26.3 moved both types to
 * {@code com.mojang.renderpearl}. Foreign mixins on either class keep vanilla allocation.
 */
@Mixin(StagedVertexBuffer.class)
abstract class StagedVertexBufferBuilderPoolMixin {
	@Unique private static final int EPHEMERA$IDLE_SLOTS = 8;
	@Unique private static final int EPHEMERA$ALL_SLOTS_MASK = (1 << EPHEMERA$IDLE_SLOTS) - 1;
	@Unique private static final MethodHandle EPHEMERA$NEW_BUILDER = ephemera$resolveBuilderConstructor();
	@Unique private static int ephemera$poolGate = -1; // -1 = unknown, 1 = allowed, 0 = foreign mixins
	@Unique private static int ephemera$directFinishGate = -1; // -1 = unknown, 1 = allowed, 0 = foreign mixins

	@Shadow private BufferBuilder lastVertexBuilder;
	@Shadow private StagedVertexBuffer.Draw lastBuildingDraw;

	@Unique private final BufferBuilder[] ephemera$idleBuilders = new BufferBuilder[EPHEMERA$IDLE_SLOTS];
	@Unique private final Object[] ephemera$idleTopologies = new Object[EPHEMERA$IDLE_SLOTS];
	@Unique private final Object[] ephemera$idleFormats = new Object[EPHEMERA$IDLE_SLOTS];
	@Unique private int ephemera$freeMask = EPHEMERA$ALL_SLOTS_MASK;
	@Unique private int ephemera$lastParkedSlot;
	@Unique private int ephemera$idleEvictCursor;
	@Unique private BufferBuilder ephemera$activeBuilder;
	@Unique private Object ephemera$activeTopology;
	@Unique private Object ephemera$activeFormat;

	@Unique
	private static MethodHandle ephemera$resolveBuilderConstructor() {
		for (Constructor<?> ctor : BufferBuilder.class.getConstructors()) {
			Class<?>[] params = ctor.getParameterTypes();
			if (params.length == 3 && params[0] == ByteBufferBuilder.class) {
				try {
					return MethodHandles.publicLookup().unreflectConstructor(ctor).asType(
						MethodType.methodType(BufferBuilder.class, ByteBufferBuilder.class, Object.class, Object.class));
				} catch (IllegalAccessException e) {
					throw new ExceptionInInitializerError(e);
				}
			}
		}
		throw new ExceptionInInitializerError("No BufferBuilder(ByteBufferBuilder, PrimitiveTopology, VertexFormat) constructor");
	}

	@Unique
	private static boolean ephemera$poolAllowed() {
		int gate = ephemera$poolGate;
		if (gate < 0) {
			gate = ClientMixinIntrospection.hasForeignMixins(StagedVertexBuffer.class)
				|| ClientMixinIntrospection.hasForeignMixins(BufferBuilder.class) ? 0 : 1;
			ephemera$poolGate = gate;
		}
		return gate == 1;
	}

	@Redirect(
		method = "getVertexBuilder",
		at = @At(value = "NEW", target = "com/mojang/blaze3d/vertex/BufferBuilder"),
		require = 1
	)
	private BufferBuilder ephemera$reuseIdleBuilder(ByteBufferBuilder buffer, @Coerce Object topology, @Coerce Object format) {
		if (!ephemera$poolAllowed()) {
			return ephemera$newBuilder(buffer, topology, format);
		}
		BufferBuilder builder = ephemera$takeIdle(topology, format);
		if (builder != null) {
			BufferBuilderResetAccess reset = (BufferBuilderResetAccess) builder;
			reset.ephemera$resetVertexPointer(-1L);
			reset.ephemera$resetVertices(0);
			reset.ephemera$resetElementsToFill(0);
			reset.ephemera$resetBuilding(true);
		} else {
			builder = ephemera$newBuilder(buffer, topology, format);
		}
		ephemera$activeBuilder = builder;
		ephemera$activeTopology = topology;
		ephemera$activeFormat = format;
		return builder;
	}

	@Unique
	private static boolean ephemera$directFinishAllowed() {
		int gate = ephemera$directFinishGate;
		if (gate < 0) {
			gate = !ClientMixinIntrospection.hasForeignMixins(StagedVertexBuffer.class)
				&& !ClientMixinIntrospection.hasForeignMixins(StagedVertexBuffer.Draw.class)
				&& !ClientMixinIntrospection.hasForeignMixins(BufferBuilder.class)
				&& !ClientMixinIntrospection.hasForeignMixins(ByteBufferBuilder.class)
				&& !ClientMixinIntrospection.hasForeignMixins(ByteBufferBuilder.Result.class)
				&& !ClientMixinIntrospection.hasForeignMixins(MeshData.class) ? 1 : 0;
			ephemera$directFinishGate = gate;
		}
		return gate == 1;
	}

	@Redirect(
		method = "finishLastVertexBuilder",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/BufferBuilder;build()Lcom/mojang/blaze3d/vertex/MeshData;"),
		require = 1
	)
	private MeshData ephemera$directFinishBuilder(BufferBuilder builder) {
		if (ephemera$directFinishAllowed() && RenderSystem.isOnRenderThread()
				&& builder instanceof BufferBuilderDirectFinishAccess direct
				&& this.lastBuildingDraw instanceof StagedDrawDirectAppend draw) {
			direct.ephemera$finishIntoStagedDraw(draw);
			return null;
		}
		return builder.build();
	}

	@Redirect(
		method = "finishLastVertexBuilder",
		at = @At(
			value = "FIELD",
			target = "Lnet/minecraft/client/renderer/StagedVertexBuffer;lastVertexBuilder:Lcom/mojang/blaze3d/vertex/BufferBuilder;",
			opcode = 181 /* PUTFIELD */
		),
		require = 1
	)
	private void ephemera$parkFinishedBuilder(StagedVertexBuffer self, BufferBuilder value) {
		BufferBuilder finished = this.lastVertexBuilder;
		this.lastVertexBuilder = value;
		if (value == null && finished != null && finished == ephemera$activeBuilder) {
			ephemera$parkIdle(finished, ephemera$activeTopology, ephemera$activeFormat);
		}
		ephemera$activeBuilder = null;
		ephemera$activeTopology = null;
		ephemera$activeFormat = null;
	}

	@Inject(method = "close", at = @At("TAIL"))
	private void ephemera$dropIdleBuilders(CallbackInfo ci) {
		Arrays.fill(ephemera$idleBuilders, null);
		Arrays.fill(ephemera$idleTopologies, null);
		Arrays.fill(ephemera$idleFormats, null);
		ephemera$freeMask = EPHEMERA$ALL_SLOTS_MASK;
		ephemera$lastParkedSlot = 0;
		ephemera$activeBuilder = null;
		ephemera$activeTopology = null;
		ephemera$activeFormat = null;
	}

	@Unique
	private BufferBuilder ephemera$takeIdle(Object topology, Object format) {
		int occupied = EPHEMERA$ALL_SLOTS_MASK & ~ephemera$freeMask;
		if (occupied == 0) {
			return null;
		}
		BufferBuilder[] idle = ephemera$idleBuilders;
		int last = ephemera$lastParkedSlot;
		if ((occupied & (1 << last)) != 0
				&& ephemera$idleTopologies[last] == topology
				&& ephemera$idleFormats[last] == format) {
			BufferBuilder hit = idle[last];
			idle[last] = null;
			ephemera$idleTopologies[last] = null;
			ephemera$idleFormats[last] = null;
			ephemera$freeMask |= 1 << last;
			return hit;
		}
		while (occupied != 0) {
			int i = Integer.numberOfTrailingZeros(occupied);
			occupied &= occupied - 1;
			if (ephemera$idleTopologies[i] == topology && ephemera$idleFormats[i] == format) {
				BufferBuilder builder = idle[i];
				idle[i] = null;
				ephemera$idleTopologies[i] = null;
				ephemera$idleFormats[i] = null;
				ephemera$freeMask |= 1 << i;
				return builder;
			}
		}
		return null;
	}

	@Unique
	private void ephemera$parkIdle(BufferBuilder builder, Object topology, Object format) {
		int free = ephemera$freeMask;
		int slot;
		if (free != 0) {
			slot = Integer.numberOfTrailingZeros(free);
			ephemera$freeMask = free & ~(1 << slot);
		} else {
			slot = ephemera$idleEvictCursor;
			ephemera$idleEvictCursor = (slot + 1) & (EPHEMERA$IDLE_SLOTS - 1);
		}
		ephemera$idleBuilders[slot] = builder;
		ephemera$idleTopologies[slot] = topology;
		ephemera$idleFormats[slot] = format;
		ephemera$lastParkedSlot = slot;
	}

	@Unique
	private static BufferBuilder ephemera$newBuilder(ByteBufferBuilder buffer, Object topology, Object format) {
		try {
			return (BufferBuilder) EPHEMERA$NEW_BUILDER.invokeExact(buffer, topology, format);
		} catch (RuntimeException | Error e) {
			throw e;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}
}
