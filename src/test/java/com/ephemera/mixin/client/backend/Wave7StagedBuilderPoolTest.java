package com.ephemera.mixin.client.backend;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Covers the Wave 7A {@link StagedVertexBufferBuilderPoolMixin}: the version-neutral constructor
 * handle builds real {@link BufferBuilder}s on this MC version, only the builder handed out by the
 * redirect is parked (after {@code finishLastVertexBuilder}'s null store), parked builders come back
 * only for the identical (topology, format) pair, and the 8-slot pool evicts round-robin.
 *
 * <p>Topology and format are looked up reflectively because MC 26.3 moved both types; resetting a
 * reused builder goes through {@link BufferBuilderResetAccess}, which only exists once Mixin applies.
 */
final class Wave7StagedBuilderPoolTest {
	private StagedVertexBufferBuilderPoolMixin pool;
	private int previousGate;
	private Object quads;
	private Object lines;
	private Object positionColor;
	private Object positionTex;

	@BeforeEach
	void createPool() throws Exception {
		pool = new StagedVertexBufferBuilderPoolMixin() {};
		previousGate = gateField().getInt(null);
		gateField().setInt(null, 1); // pretend the foreign-mixin scan already passed

		Class<?> topologyType = builderConstructor().getParameterTypes()[1];
		quads = enumConstant(topologyType, "QUADS");
		lines = enumConstant(topologyType, "LINES");
		positionColor = DefaultVertexFormat.class.getField("POSITION_COLOR").get(null);
		positionTex = DefaultVertexFormat.class.getField("POSITION_TEX").get(null);
	}

	@AfterEach
	void restoreGate() throws Exception {
		gateField().setInt(null, previousGate);
	}

	private static Constructor<?> builderConstructor() {
		for (Constructor<?> ctor : BufferBuilder.class.getConstructors()) {
			if (ctor.getParameterCount() == 3 && ctor.getParameterTypes()[0] == ByteBufferBuilder.class) {
				return ctor;
			}
		}
		throw new AssertionError("BufferBuilder(ByteBufferBuilder, PrimitiveTopology, VertexFormat) missing");
	}

	private static Object enumConstant(Class<?> type, String name) {
		for (Object constant : type.getEnumConstants()) {
			if (((Enum<?>) constant).name().equals(name)) {
				return constant;
			}
		}
		throw new AssertionError(type + " has no " + name);
	}

	private static Field field(String name) throws Exception {
		Field f = StagedVertexBufferBuilderPoolMixin.class.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	private static Field gateField() throws Exception {
		return field("ephemera$poolGate");
	}

	private Object call(String name, Class<?>[] types, Object... args) throws Exception {
		Method m = StagedVertexBufferBuilderPoolMixin.class.getDeclaredMethod(name, types);
		m.setAccessible(true);
		return m.invoke(pool, args);
	}

	private BufferBuilder handOut(Object topology, Object format) throws Exception {
		return (BufferBuilder) call("ephemera$reuseIdleBuilder",
			new Class<?>[] {ByteBufferBuilder.class, Object.class, Object.class}, null, topology, format);
	}

	/** Mirrors finishLastVertexBuilder: lastVertexBuilder holds the built builder, then is nulled. */
	private void finish(BufferBuilder built) throws Exception {
		field("lastVertexBuilder").set(pool, built);
		call("ephemera$parkFinishedBuilder", new Class<?>[] {StagedVertexBuffer.class, BufferBuilder.class}, null, null);
		assertNull(field("lastVertexBuilder").get(pool), "the redirected store must still clear lastVertexBuilder");
	}

	private BufferBuilder takeIdle(Object topology, Object format) throws Exception {
		return (BufferBuilder) call("ephemera$takeIdle", new Class<?>[] {Object.class, Object.class}, topology, format);
	}

	private static boolean building(BufferBuilder builder) throws Exception {
		Field f = BufferBuilder.class.getDeclaredField("building");
		f.setAccessible(true);
		return f.getBoolean(builder);
	}

	@Test
	void missesConstructFreshBuildersThroughTheVersionNeutralHandle() throws Exception {
		BufferBuilder first = handOut(quads, positionColor);
		assertNotNull(first);
		assertSame(BufferBuilder.class, first.getClass());
		assertTrue(building(first), "a constructed builder starts building");
		assertNotSame(first, handOut(quads, positionColor), "an empty pool must construct every time");
	}

	@Test
	void finishedBuilderComesBackOnlyForTheIdenticalKey() throws Exception {
		BufferBuilder built = handOut(quads, positionColor);
		finish(built);

		assertNull(takeIdle(lines, positionColor), "a different topology must never reuse the builder");
		assertNull(takeIdle(quads, positionTex), "a different format must never reuse the builder");
		assertSame(built, takeIdle(quads, positionColor), "the identical pair must get the parked builder");
		assertNull(takeIdle(quads, positionColor), "a parked builder is handed out once");
	}

	@Test
	void onlyTheHandedOutBuilderIsParked() throws Exception {
		BufferBuilder ours = handOut(quads, positionColor);
		BufferBuilder foreign = (BufferBuilder) builderConstructor().newInstance(null, quads, positionColor);
		finish(foreign); // lastVertexBuilder replaced behind the redirect's back
		assertNull(takeIdle(quads, positionColor), "a builder the redirect did not hand out must not be parked");

		finish(ours);
		assertNull(takeIdle(quads, positionColor), "the active slot is cleared by every finish, even unparked ones");
	}

	@Test
	void foreignMixinGateNeverParks() throws Exception {
		gateField().setInt(null, 0);
		BufferBuilder built = handOut(quads, positionColor);
		finish(built);
		assertNull(takeIdle(quads, positionColor), "foreign-mixin installs keep vanilla allocation");
	}

	@Test
	void fullPoolEvictsRoundRobin() throws Exception {
		BufferBuilder[] parked = new BufferBuilder[9];
		Object[] formats = new Object[9];
		for (int i = 0; i < parked.length; i++) {
			formats[i] = new Object(); // distinct identity keys, as distinct VertexFormat instances would be
			parked[i] = (BufferBuilder) builderConstructor().newInstance(null, quads, positionColor);
			call("ephemera$parkIdle", new Class<?>[] {BufferBuilder.class, Object.class, Object.class},
				parked[i], quads, formats[i]);
		}
		assertNull(takeIdle(quads, formats[0]), "the ninth park evicts the first slot");
		for (int i = 1; i < parked.length; i++) {
			assertSame(parked[i], takeIdle(quads, formats[i]));
		}
	}
}
