package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.FrontendPipelineUniforms;
import com.ephemera.render.backend.RenderThreadTextureBindings;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.DeviceLimits;
import com.mojang.renderpearl.api.device.DeviceType;
import com.mojang.renderpearl.api.device.HintsAndWorkarounds;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.frontend.FrontendRenderPipeline;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.function.Supplier;
import org.joml.Vector4fc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the Wave 8A {@link FrontendRenderPassMixin} overwrites against real 26.3 types: fast-path
 * no-op rebinds stay backend-call free, validation edge cases throw vanilla's exact exception
 * types and messages (verified against the 26.3 {@code FrontendRenderPass} bytecode), the
 * cache-disabled fallback updates the vanilla {@code uniforms} map and pipeline slots through the
 * shadowed private {@code setUniform(String, Object)}, the flat-cache re-upload loop targets the
 * pipeline's slots, and repeated texture binds reuse one {@link TextureViewAndSampler} record
 * from the shared render-thread cache.
 *
 * <p>{@code FrontendRenderPipeline} is a final record (its duck interface only exists once the
 * mixin applies), so fast-path uniform binds run with an unbound pipeline and the re-upload loop
 * is exercised through {@link FrontendRenderPassMixin#ephemera$reuploadPipelineUniforms}.
 */
final class Wave8FrontendRenderPass263Test {
	private static final Field CONFIG_FIELD;
	private static final Field RENDER_THREAD_FIELD;

	static {
		try {
			CONFIG_FIELD = com.ephemera.EphemeraCommon.class.getDeclaredField("config");
			CONFIG_FIELD.setAccessible(true);
			RENDER_THREAD_FIELD = RenderSystem.class.getDeclaredField("renderThread");
			RENDER_THREAD_FIELD.setAccessible(true);
		} catch (ReflectiveOperationException reflectionFailure) {
			throw new ExceptionInInitializerError(reflectionFailure);
		}
	}

	/** Records the backend calls the overwritten methods make. */
	private static final class RecordingBackend implements RenderPassBackend {
		final List<BackendRenderPipeline> pipelines = new ArrayList<>();
		final List<Integer> uniformSlots = new ArrayList<>();
		final List<Object> uniformValues = new ArrayList<>();
		final List<Integer> vertexSlots = new ArrayList<>();
		final List<GpuBufferSlice> vertexSlices = new ArrayList<>();
		final List<IndexType> indexTypes = new ArrayList<>();

		@Override
		public void setUniform(int slot, Object value) {
			uniformSlots.add(slot);
			uniformValues.add(value);
		}

		@Override
		public void pushDebugGroup(Supplier<String> label) {}

		@Override
		public void popDebugGroup() {}

		@Override
		public void setPipeline(BackendRenderPipeline pipeline) {
			pipelines.add(pipeline);
		}

		@Override
		public void pushConstants(ByteBuffer constants) {}

		@Override
		public void enableScissor(int x, int y, int width, int height) {}

		@Override
		public void disableScissor() {}

		@Override
		public void setVertexBuffer(int slot, GpuBufferSlice slice) {
			vertexSlots.add(slot);
			vertexSlices.add(slice);
		}

		@Override
		public void setIndexBuffer(GpuBuffer buffer, IndexType type) {
			indexTypes.add(type);
		}

		@Override
		public void drawIndexed(int firstIndex, int indexCount, int firstInstance, int instanceCount, int baseVertex) {}

		@Override
		public void multiDrawIndexed(java.nio.IntBuffer firstIndex, int indexCount, int firstInstance, int instanceCount) {}

		@Override
		public void multiDrawIndexed(org.lwjgl.PointerBuffer firstIndex, java.nio.IntBuffer indexDrawCounts, java.nio.IntBuffer firstInstances, int baseVertex) {}

		@Override
		public void drawIndexedIndirect(GpuBufferSlice indirectBuffer, int drawCount) {}

		@Override
		public void draw(int firstVertex, int vertexCount, int firstInstance, int instanceCount) {}

		@Override
		public void multiDraw(java.nio.IntBuffer firstVertex, int vertexCount, int firstInstance, int instanceCount) {}

		@Override
		public void multiDraw(java.nio.IntBuffer firstVertex, java.nio.IntBuffer vertexCounts, int firstInstance) {}

		@Override
		public void drawIndirect(GpuBufferSlice indirectBuffer, int drawCount) {}

		@Override
		public void writeTimestamp(GpuQueryPool queryPool, int index) {}
	}

	private static final class TestBuffer implements GpuBuffer {
		final long size;
		final int usage;
		boolean closed;

		TestBuffer(long size, int usage) {
			this.size = size;
			this.usage = usage;
		}

		@Override
		public long size() {
			return size;
		}

		@Override
		public int usage() {
			return usage;
		}

		@Override
		public boolean isClosed() {
			return closed;
		}

		@Override
		public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void close() {
			closed = true;
		}
	}

	private static final class TestTexture implements GpuTexture {
		final GpuFormat format;

		TestTexture(GpuFormat format) {
			this.format = format;
		}

		@Override
		public int getWidth(int mipLevel) {
			return 4;
		}

		@Override
		public int getHeight(int mipLevel) {
			return 4;
		}

		@Override
		public int getDepthOrLayers() {
			return 1;
		}

		@Override
		public int getMipLevels() {
			return 1;
		}

		@Override
		public GpuFormat getFormat() {
			return format;
		}

		@Override
		public int usage() {
			return 0;
		}

		@Override
		public String getLabel() {
			return "test";
		}

		@Override
		public boolean isClosed() {
			return false;
		}

		@Override
		public void close() {}
	}

	private static final class TestView implements GpuTextureView {
		final GpuFormat format;
		boolean closed;

		TestView(GpuFormat format) {
			this.format = format;
		}

		@Override
		public boolean isClosed() {
			return closed;
		}

		@Override
		public GpuTexture texture() {
			return new TestTexture(format);
		}

		@Override
		public int baseMipLevel() {
			return 0;
		}

		@Override
		public int mipLevels() {
			return 1;
		}

		@Override
		public int getWidth(int mipLevel) {
			return 4;
		}

		@Override
		public int getHeight(int mipLevel) {
			return 4;
		}

		@Override
		public void close() {}
	}

	private static final class TestSampler implements GpuSampler {
		@Override
		public AddressMode getAddressModeU() {
			return AddressMode.REPEAT;
		}

		@Override
		public AddressMode getAddressModeV() {
			return AddressMode.REPEAT;
		}

		@Override
		public FilterMode getMinFilter() {
			return FilterMode.NEAREST;
		}

		@Override
		public FilterMode getMagFilter() {
			return FilterMode.NEAREST;
		}

		@Override
		public int getMaxAnisotropy() {
			return 1;
		}

		@Override
		public OptionalDouble getMaxLod() {
			return OptionalDouble.empty();
		}

		@Override
		public boolean isClosed() {
			return false;
		}

		@Override
		public void close() {}
	}

	private static final class TestBackendPipeline implements BackendRenderPipeline {
		@Override
		public boolean isClosed() {
			return false;
		}

		@Override
		public void close() {}
	}

	private static final class TestCompiledPipeline implements CompiledRenderPipeline {
		@Override
		public boolean isClosed() {
			return false;
		}

		@Override
		public void close() {}
	}

	private FrontendRenderPassMixin pass;
	private RecordingBackend backend;
	private Thread previousRenderThread;
	private Object previousConfig;

	@BeforeEach
	void createPass() throws Exception {
		previousRenderThread = (Thread) RENDER_THREAD_FIELD.get(null);
		previousConfig = CONFIG_FIELD.get(null);
		CONFIG_FIELD.set(null, new com.ephemera.core.config.EphemeraConfig());
		RENDER_THREAD_FIELD.set(null, Thread.currentThread());

		backend = new RecordingBackend();
		pass = new FrontendRenderPassMixin() {};
		setField("backend", backend);
		setField("deviceLimits", new DeviceLimits(4, 256, 2048, 1L << 30, 4, 8, 1024));
		setField("device", fakeDevice(256));
		setField("uniforms", new HashMap<String, Object>());
		setField("vertexBuffers", new GpuBufferSlice[16]);
		setField("indexBuffer", null);
		enableCache();
	}

	@AfterEach
	void restoreStatics() throws Exception {
		RENDER_THREAD_FIELD.set(null, previousRenderThread);
		CONFIG_FIELD.set(null, previousConfig);
	}

	private void setField(String name, Object value) {
		try {
			Field field = FrontendRenderPassMixin.class.getDeclaredField(name);
			field.setAccessible(true);
			field.set(pass, value);
		} catch (ReflectiveOperationException failure) {
			throw new IllegalStateException(failure);
		}
	}

	private Object getField(String name) {
		try {
			Field field = FrontendRenderPassMixin.class.getDeclaredField(name);
			field.setAccessible(true);
			return field.get(pass);
		} catch (ReflectiveOperationException failure) {
			throw new IllegalStateException(failure);
		}
	}

	private void enableCache() {
		setField("ephemera$cacheEnabled", true);
		setField("ephemera$minUniformAlign", 256);
		setField("ephemera$uNames", new String[16]);
		setField("ephemera$uVals", new Object[16]);
		setField("ephemera$uCount", 0);
	}

	private String[] cachedNames() {
		return (String[]) getField("ephemera$uNames");
	}

	private Object[] cachedValues() {
		return (Object[]) getField("ephemera$uVals");
	}

	private int cachedCount() {
		return (int) getField("ephemera$uCount");
	}

	/** A real {@link FrontendRenderPipeline} record with the given uniform slot table. */
	private FrontendRenderPipeline realPipeline(List<ColorTargetState> targets, String[] names, int[] slots) {
		Object2IntOpenHashMap<String> uniformIndices = new Object2IntOpenHashMap<>();
		for (int i = 0; i < names.length; i++) {
			uniformIndices.put(names[i], slots[i]);
		}
		return new FrontendRenderPipeline(
			"test-pipeline", new TestBackendPipeline(), List.of(), uniformIndices, List.of(), targets, false, 0
		);
	}

	private void bindMatchingPipeline() {
		RenderPassDescriptor.Attachment<Optional<Vector4fc>> attachment =
			new RenderPassDescriptor.Attachment<>(new TestView(GpuFormat.RGBA8_UNORM), Optional.empty());
		setField("colorAttachments", Arrays.asList(attachment));
		setField("boundPipeline", realPipeline(
			List.of(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_ALL)),
			new String[] {"u"}, new int[] {5}
		));
	}

	private GpuBufferSlice vertexSlice() {
		return new GpuBufferSlice(new TestBuffer(1024, GpuBuffer.USAGE_VERTEX), 0L, 1024L);
	}

	@Test
	void samePipelineRebindReturnsBeforeValidationAndBackend() {
		FrontendRenderPipeline first = realPipeline(
			List.of(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_ALL)),
			new String[] {"u"}, new int[] {5}
		);
		setField("colorAttachments", Arrays.asList(
			new RenderPassDescriptor.Attachment<>(new TestView(GpuFormat.RGBA8_UNORM), Optional.empty())
		));
		setField("boundPipeline", first);

		// Rebinding the already-bound pipeline returns before validation and before the backend;
		// a changed pipeline's re-upload runs through ephemera$reuploadPipelineUniforms, covered
		// by its own test below.
		pass.setPipeline(first);
		assertEquals(0, backend.pipelines.size());
	}

	@Test
	void nonFrontendPipelineThrowsVanillaMessage() {
		TestCompiledPipeline compiled = new TestCompiledPipeline();
		IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> pass.setPipeline(compiled));
		assertEquals("Pipeline must be instance of FrontendCompiledRenderPipeline", thrown.getMessage());
	}

	@Test
	void attachmentCountMismatchThrowsVanillaMessage() {
		setField("colorAttachments", Arrays.asList(
			new RenderPassDescriptor.Attachment<>(new TestView(GpuFormat.RGBA8_UNORM), Optional.empty()),
			new RenderPassDescriptor.Attachment<>(new TestView(GpuFormat.RGBA8_UNORM), Optional.empty())
		));
		FrontendRenderPipeline pipeline = realPipeline(
			List.of(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_ALL)),
			new String[] {"u"}, new int[] {5}
		);
		IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> pass.setPipeline(pipeline));
		assertEquals("Render pass color attachment count must match pipeline color target state count.", thrown.getMessage());
	}

	@Test
	void attachmentFormatMismatchThrowsVanillaMessageAtIndex() {
		setField("colorAttachments", Arrays.asList(
			new RenderPassDescriptor.Attachment<>(new TestView(GpuFormat.RGBA8_UNORM), Optional.empty())
		));
		FrontendRenderPipeline pipeline = realPipeline(
			List.of(new ColorTargetState(Optional.empty(), GpuFormat.R8_UNORM, ColorTargetState.WRITE_ALL)),
			new String[] {"u"}, new int[] {5}
		);
		IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> pass.setPipeline(pipeline));
		assertEquals("Render pass color attachment 0 format doesn't match pipeline format.", thrown.getMessage());
	}

	@Test
	void reuploadLoopUploadsCachedUniformsIntoPipelineSlots() {
		GpuBufferSlice slice = new GpuBufferSlice(new TestBuffer(512, GpuBuffer.USAGE_UNIFORM), 0L, 512L);
		setField("ephemera$uNames", new String[] {"u", null, null, null});
		setField("ephemera$uVals", new Object[] {slice, null, null, null});
		setField("ephemera$uCount", 1);

		Object2IntOpenHashMap<String> slotLookup = new Object2IntOpenHashMap<>();
		slotLookup.put("u", 7);
		FrontendPipelineUniforms duck = new FrontendPipelineUniforms() {
			@Override
			public String[] ephemera$uniformNames() {
				return new String[] {"u", "notCached"};
			}

			@Override
			public int[] ephemera$uniformSlots() {
				return new int[] {7, 3};
			}

			@Override
			public int ephemera$findSlot(String name) {
				return slotLookup.getOrDefault(name, -1);
			}
		};
		pass.ephemera$reuploadPipelineUniforms(duck);
		assertEquals(1, backend.uniformSlots.size());
		assertEquals(7, backend.uniformSlots.get(0));
		assertSame(slice, backend.uniformValues.get(0));
	}

	@Test
	void cacheDisabledSetPipelineUploadsEveryVanillaUniform() {
		enableCache();
		setField("ephemera$cacheEnabled", false);
		bindMatchingPipeline();
		FrontendRenderPipeline pipeline = (FrontendRenderPipeline) getField("boundPipeline");

		TextureViewAndSampler record = new TextureViewAndSampler(new TestView(GpuFormat.RGBA8_UNORM), new TestSampler());
		((HashMap<String, Object>) getField("uniforms")).put("u", record);
		((HashMap<String, Object>) getField("uniforms")).put("notInPipeline", record);
		pass.setPipeline(pipeline);
		assertEquals(1, backend.pipelines.size());
		// Only the map entry that is a pipeline uniform uploads, through the vanilla map path.
		assertEquals(1, backend.uniformSlots.size());
		assertEquals(5, backend.uniformSlots.get(0));
		assertSame(record, backend.uniformValues.get(0));
		assertFalse((boolean) getField("constantsPushed"));
	}

	@Test
	void sameTexturePairRebindKeepsTheCachedRecord() {
		TestView view = new TestView(GpuFormat.RGBA8_UNORM);
		TestSampler sampler = new TestSampler();
		pass.setUniform("u", view, sampler);
		Object firstRecord = cachedValues()[0];
		assertEquals(1, cachedCount());
		assertInstanceOf(TextureViewAndSampler.class, firstRecord);

		pass.setUniform("u", view, sampler);
		assertEquals(1, cachedCount());
		assertSame(firstRecord, cachedValues()[0]);
	}

	@Test
	void textureRecordIsSharedAcrossPassesFromTheRenderThreadCache() throws Exception {
		TestView view = new TestView(GpuFormat.RGBA8_UNORM);
		TestSampler sampler = new TestSampler();
		pass.setUniform("u", view, sampler);

		RecordingBackend otherBackend = new RecordingBackend();
		FrontendRenderPassMixin otherPass = new FrontendRenderPassMixin() {};
		Field field = FrontendRenderPassMixin.class.getDeclaredField("backend");
		field.setAccessible(true);
		field.set(otherPass, otherBackend);
		field = FrontendRenderPassMixin.class.getDeclaredField("ephemera$cacheEnabled");
		field.setAccessible(true);
		field.set(otherPass, true);
		field = FrontendRenderPassMixin.class.getDeclaredField("ephemera$uNames");
		field.setAccessible(true);
		field.set(otherPass, new String[16]);
		field = FrontendRenderPassMixin.class.getDeclaredField("ephemera$uVals");
		field.setAccessible(true);
		field.set(otherPass, new Object[16]);

		otherPass.setUniform("u", view, sampler);
		Field countField = FrontendRenderPassMixin.class.getDeclaredField("ephemera$uCount");
		countField.setAccessible(true);
		assertEquals(1, countField.getInt(otherPass));
		field = FrontendRenderPassMixin.class.getDeclaredField("ephemera$uVals");
		field.setAccessible(true);
		assertSame(cachedValues()[0], ((Object[]) field.get(otherPass))[0]);
	}

	@Test
	void sharedTextureBindingCacheHandsOutTheSameRecordForRealViews() {
		TestView view = new TestView(GpuFormat.RGBA8_UNORM);
		TestSampler sampler = new TestSampler();
		Object first = RenderThreadTextureBindings.INSTANCE.getOrCreate(view, sampler);
		Object second = RenderThreadTextureBindings.INSTANCE.getOrCreate(view, sampler);
		assertInstanceOf(TextureViewAndSampler.class, first);
		assertSame(first, second);
		assertSame(view, ((TextureViewAndSampler) first).view());
		assertSame(sampler, ((TextureViewAndSampler) first).sampler());
		RenderThreadTextureBindings.INSTANCE.clear();
	}

	@Test
	void bothNullClearsTheFlatCacheEntry() {
		TestView view = new TestView(GpuFormat.RGBA8_UNORM);
		TestSampler sampler = new TestSampler();
		pass.setUniform("u", view, sampler);
		assertEquals(1, cachedCount());

		pass.setUniform("u", null, null);
		assertEquals(0, cachedCount());
		assertNull(cachedNames()[0]);
		assertNull(cachedValues()[0]);
	}

	@Test
	void halfNullPairThrowsVanillaMessage() {
		TestView view = new TestView(GpuFormat.RGBA8_UNORM);
		IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
			() -> pass.setUniform("u", view, null));
		assertEquals("textureView and sampler must both or neither be null", thrown.getMessage());
	}

	@Test
	void cacheDisabledTextureBindUpdatesVanillaUniformsMap() {
		setField("ephemera$cacheEnabled", false);
		bindMatchingPipeline();
		FrontendRenderPipeline pipeline = (FrontendRenderPipeline) getField("boundPipeline");
		setField("boundPipeline", pipeline);
		TestView view = new TestView(GpuFormat.RGBA8_UNORM);
		TestSampler sampler = new TestSampler();

		pass.setUniform("u", view, sampler);
		Object stored = ((HashMap<String, Object>) getField("uniforms")).get("u");
		assertInstanceOf(TextureViewAndSampler.class, stored);
		assertSame(view, ((TextureViewAndSampler) stored).view());
		assertSame(sampler, ((TextureViewAndSampler) stored).sampler());
		assertEquals(1, backend.uniformSlots.size());
		assertEquals(5, backend.uniformSlots.get(0));
		assertSame(stored, backend.uniformValues.get(0));
	}

	@Test
	void cacheDisabledBothNullRemovesAndUploadsNull() {
		setField("ephemera$cacheEnabled", false);
		bindMatchingPipeline();
		((HashMap<String, Object>) getField("uniforms")).put(
			"u", new TextureViewAndSampler(new TestView(GpuFormat.RGBA8_UNORM), new TestSampler()));

		pass.setUniform("u", null, null);
		assertNull(((HashMap<String, Object>) getField("uniforms")).get("u"));
		assertEquals(1, backend.uniformSlots.size());
		assertEquals(5, backend.uniformSlots.get(0));
		assertNull(backend.uniformValues.get(0));
	}

	@Test
	void wholeBufferUniformCachesExactlyOneSlice() {
		TestBuffer buffer = new TestBuffer(512, GpuBuffer.USAGE_UNIFORM);
		pass.setUniform("u", buffer);
		assertEquals(1, cachedCount());
		assertInstanceOf(GpuBufferSlice.class, cachedValues()[0]);
		Object slice = cachedValues()[0];

		pass.setUniform("u", buffer);
		assertEquals(1, cachedCount());
		assertSame(slice, cachedValues()[0]);
	}

	/** A {@link GpuDeviceBackend} proxy whose only real answer is the device info with the given alignment. */
	private GpuDeviceBackend fakeDevice(int alignment) {
		return (GpuDeviceBackend) Proxy.newProxyInstance(
			GpuDeviceBackend.class.getClassLoader(),
			new Class<?>[] {GpuDeviceBackend.class},
			(Object proxy, Method method, Object[] args) -> {
				if (method.getName().equals("getDeviceInfo")) {
					return new DeviceInfo(
						"test", "vendor", "driver", true, "gl", 1.0F,
						new DeviceLimits(4, alignment, 2048, 1L << 30, 4, 8, 1024),
						new DeviceFeatures(false, false, false, false, false, false, false, false),
						Set.of(), new HintsAndWorkarounds(false, false, false, false), DeviceType.OTHER
					);
				}
				if (method.getReturnType() == boolean.class) {
					return false;
				}
				return null;
			}
		);
	}

	@Test
	void misalignedSliceThrowsVanillaMessageThroughTheLiveAlignment() {
		setField("device", fakeDevice(256));
		GpuBufferSlice misaligned = new GpuBufferSlice(new TestBuffer(4096, GpuBuffer.USAGE_UNIFORM), 100L, 512L);

		IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> pass.setUniform("u", misaligned));
		assertEquals("Uniform buffer offset must be aligned to 256", thrown.getMessage());
	}

	@Test
	void cacheDisabledAlignedSliceUpdatesVanillaUniformsMap() {
		setField("ephemera$cacheEnabled", false);
		bindMatchingPipeline();
		GpuBufferSlice slice = new GpuBufferSlice(new TestBuffer(4096, GpuBuffer.USAGE_UNIFORM), 256L, 512L);

		pass.setUniform("u", slice);
		assertSame(slice, ((HashMap<String, Object>) getField("uniforms")).get("u"));
		assertEquals(1, backend.uniformSlots.size());
		assertEquals(5, backend.uniformSlots.get(0));
		assertSame(slice, backend.uniformValues.get(0));
	}

	@Test
	void vertexBufferSlotRangeThrowsVanillaMessages() {
		IllegalArgumentException negative = assertThrows(IllegalArgumentException.class, () -> pass.setVertexBuffer(-1, vertexSlice()));
		assertEquals("Vertex buffer slot is out of range: -1", negative.getMessage());
		IllegalArgumentException tooBig = assertThrows(IllegalArgumentException.class, () -> pass.setVertexBuffer(16, vertexSlice()));
		assertEquals("Vertex buffer slot is out of range: 16", tooBig.getMessage());
	}

	@Test
	void vertexBufferUsageAndClosedValidationThrowsVanillaMessages() {
		IllegalStateException noUsage = assertThrows(IllegalStateException.class,
			() -> pass.setVertexBuffer(0, new GpuBufferSlice(new TestBuffer(1024, 0), 0L, 1024L)));
		assertEquals("Vertex buffer at slot 0 doesn't have GpuBuffer.USAGE_VERTEX flag!", noUsage.getMessage());

		TestBuffer closedBuffer = new TestBuffer(1024, GpuBuffer.USAGE_VERTEX);
		closedBuffer.closed = true;
		IllegalStateException closed = assertThrows(IllegalStateException.class,
			() -> pass.setVertexBuffer(0, new GpuBufferSlice(closedBuffer, 0L, 1024L)));
		assertEquals("Vertex buffer at slot 0 has been closed!", closed.getMessage());
	}

	@Test
	void sameVertexBufferRebindReturnsEarly() {
		TestBuffer buffer = new TestBuffer(1024, GpuBuffer.USAGE_VERTEX);
		pass.setVertexBuffer(0, new GpuBufferSlice(buffer, 0L, 1024L));
		assertEquals(1, backend.vertexSlices.size());

		pass.setVertexBuffer(0, new GpuBufferSlice(buffer, 0L, 1024L));
		assertEquals(1, backend.vertexSlices.size());

		pass.setVertexBuffer(0, null);
		assertEquals(2, backend.vertexSlices.size());
		assertNull(backend.vertexSlices.get(1));

		pass.setVertexBuffer(0, null);
		assertEquals(2, backend.vertexSlices.size());
	}

	@Test
	void vertexBufferStoresAndCallsBackendForChangedSlices() {
		GpuBufferSlice first = vertexSlice();
		pass.setVertexBuffer(0, first);
		assertEquals(1, backend.vertexSlices.size());

		GpuBufferSlice moved = new GpuBufferSlice(first.buffer(), 256L, 768L);
		pass.setVertexBuffer(0, moved);
		assertEquals(2, backend.vertexSlices.size());
		assertSame(moved, backend.vertexSlices.get(1));
		assertSame(moved, ((GpuBufferSlice[]) getField("vertexBuffers"))[0]);
	}

	@Test
	void indexBufferCancelsOnlyOnIdenticalBufferAndType() {
		TestBuffer buffer = new TestBuffer(2048, GpuBuffer.USAGE_INDEX);
		pass.setIndexBuffer(buffer, IndexType.SHORT);
		assertEquals(1, backend.indexTypes.size());

		pass.setIndexBuffer(buffer, IndexType.SHORT);
		assertEquals(1, backend.indexTypes.size());

		pass.setIndexBuffer(buffer, IndexType.INT);
		assertEquals(2, backend.indexTypes.size());
	}

	@Test
	void uniformScratchArraysRecycleOnCloseAndIgnoreDoubleClose() throws Exception {
		Method recycle = FrontendRenderPassMixin.class.getDeclaredMethod(
			"ephemera$recycleCacheArrays", org.spongepowered.asm.mixin.injection.callback.CallbackInfo.class);
		recycle.setAccessible(true);
		Field poolSizeField = FrontendRenderPassMixin.class.getDeclaredField("ephemera$poolSize");
		poolSizeField.setAccessible(true);
		Field namePoolField = FrontendRenderPassMixin.class.getDeclaredField("EPHEMERA$NAME_POOL");
		namePoolField.setAccessible(true);
		Field valPoolField = FrontendRenderPassMixin.class.getDeclaredField("EPHEMERA$VAL_POOL");
		valPoolField.setAccessible(true);

		// Reset static pool state for deterministic assertions.
		poolSizeField.setInt(null, 0);
		Arrays.fill((String[][]) namePoolField.get(null), null);
		Arrays.fill((Object[][]) valPoolField.get(null), null);

		String[] originalNames = cachedNames();
		Object[] originalVals = cachedValues();
		setField("ephemera$pooledArrays", true);
		pass.setUniform("u", new TestBuffer(512, GpuBuffer.USAGE_UNIFORM));
		assertEquals(1, cachedCount());

		recycle.invoke(pass, new Object[] {null});
		assertEquals(1, poolSizeField.getInt(null));
		assertNull(getField("ephemera$uNames"));
		assertNull(getField("ephemera$uVals"));
		assertNull(originalNames[0], "recycled name array must be scrubbed");
		assertNull(originalVals[0], "recycled value array must be scrubbed");
		assertSame(originalNames, ((String[][]) namePoolField.get(null))[0]);
		assertSame(originalVals, ((Object[][]) valPoolField.get(null))[0]);

		// Second close must be a no-op and never duplicate pool entries.
		recycle.invoke(pass, new Object[] {null});
		assertEquals(1, poolSizeField.getInt(null));

		// Clean up static pool before returning.
		poolSizeField.setInt(null, 0);
		Arrays.fill((String[][]) namePoolField.get(null), null);
		Arrays.fill((Object[][]) valPoolField.get(null), null);
	}

	private static void assertInstanceOf(Class<?> type, Object value) {
		assertNotNull(value);
		assertTrue(type.isInstance(value), value.getClass().getName() + " is not a " + type.getName());
	}
}
