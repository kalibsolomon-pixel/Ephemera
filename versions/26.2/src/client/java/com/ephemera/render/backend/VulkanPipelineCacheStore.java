package com.ephemera.render.backend;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared, disk-persisted {@code VkPipelineCache} for both vanilla Blaze3D / RenderPearl graphics
 * pipelines and Ephemera's {@code VK_EXT_mesh_shader} pipelines.
 *
 * <p>Vanilla passes {@code VK_NULL_HANDLE} to every {@code vkCreateGraphicsPipelines} call, so
 * first-time shader/pipeline compilations (newly seen biome/dimension/UI/entity render states)
 * trigger driver-side LLVM/ISA compilation stalls on every launch. Sharing one device-wide cache
 * and persisting it with vendor/device/driver/UUID validation eliminates repeat pipeline hitches
 * across sessions and shares SPIR-V/ISA optimizations across pipelines within a session.
 */
public final class VulkanPipelineCacheStore {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/VkPipelineCache");
	private static final long MAGIC = 0x3143504B56485045L; // "EPHVKPC1" little-endian
	private static final int HEADER_BYTES = 8 + 4 + 4 + 4 + 16; // magic + vendor + device + driver + uuid
	private static final long MAX_CACHE_FILE_BYTES = 64L * 1024L * 1024L;
	private static final String CACHE_FILE_NAME = "ephemera_vk_pipeline_cache.bin";

	private static final Object LOCK = new Object();
	private static long activeDeviceAddr;
	private static long activeCacheHandle;
	private static int activeVendorId;
	private static int activeDeviceId;
	private static int activeDriverVersion;
	private static byte[] activeUuid;
	/** Device whose cache creation failed; skips re-querying and re-reading the file on every compile. */
	private static long failedDeviceAddr;

	private VulkanPipelineCacheStore() {}

	/**
	 * Returns the shared {@code VkPipelineCache} handle for {@code vkDevice}, loading any
	 * compatible on-disk blob on first use, or {@code 0L} ({@code VK_NULL_HANDLE}) on failure.
	 */
	public static long getOrCreate(VkDevice vkDevice) {
		if (vkDevice == null) {
			return 0L;
		}
		long devAddr = vkDevice.address();
		synchronized (LOCK) {
			if (activeDeviceAddr == devAddr && activeCacheHandle != 0L) {
				return activeCacheHandle;
			}
			if (failedDeviceAddr == devAddr) {
				return 0L;
			}
			int vendorId;
			int deviceId;
			int driverVersion;
			byte[] uuid = new byte[VK10.VK_UUID_SIZE];
			try (MemoryStack stack = MemoryStack.stackPush()) {
				VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
				VK10.vkGetPhysicalDeviceProperties(vkDevice.getPhysicalDevice(), props);
				vendorId = props.vendorID();
				deviceId = props.deviceID();
				driverVersion = props.driverVersion();
				ByteBuffer uuidBuf = props.pipelineCacheUUID();
				for (int i = 0; i < VK10.VK_UUID_SIZE; i++) {
					uuid[i] = uuidBuf.get(i);
				}
			} catch (Throwable t) {
				LOGGER.debug("Failed to query Vulkan physical device properties for pipeline cache: {}", t.toString());
				failedDeviceAddr = devAddr;
				return 0L;
			}

			byte[] initialBlob = readValidatedBlob(vendorId, deviceId, driverVersion, uuid);
			long handle = createVkCache(vkDevice, initialBlob);
			if (handle == 0L && initialBlob != null) {
				// Driver rejected cached blob despite matching UUID — fall back to an empty cache.
				handle = createVkCache(vkDevice, null);
			}
			if (handle != 0L) {
				activeDeviceAddr = devAddr;
				activeCacheHandle = handle;
				activeVendorId = vendorId;
				activeDeviceId = deviceId;
				activeDriverVersion = driverVersion;
				activeUuid = uuid;
				if (initialBlob != null) {
					LOGGER.info("Loaded Vulkan pipeline cache ({} KB)", initialBlob.length / 1024);
				}
			} else {
				failedDeviceAddr = devAddr;
			}
			return handle;
		}
	}

	/** Persists the active cache blob atomically to disk and destroys the {@code VkPipelineCache}. */
	public static void saveAndDestroy(VkDevice vkDevice) {
		if (vkDevice == null) {
			return;
		}
		long devAddr = vkDevice.address();
		long handle;
		int vendorId;
		synchronized (LOCK) {
			if (failedDeviceAddr == devAddr) {
				// The device is closing; a later device may reuse this native address.
				failedDeviceAddr = 0L;
			}
		}
		int deviceId;
		int driverVersion;
		byte[] uuid;
		synchronized (LOCK) {
			if (activeDeviceAddr != devAddr || activeCacheHandle == 0L) {
				return;
			}
			handle = activeCacheHandle;
			vendorId = activeVendorId;
			deviceId = activeDeviceId;
			driverVersion = activeDriverVersion;
			uuid = activeUuid;
			activeDeviceAddr = 0L;
			activeCacheHandle = 0L;
			activeUuid = null;
		}
		try {
			byte[] data = extractCacheBlob(vkDevice, handle);
			if (data != null && data.length > 0 && uuid != null) {
				writeValidatedBlob(vendorId, deviceId, driverVersion, uuid, data);
			}
		} catch (Throwable t) {
			LOGGER.debug("Failed to persist Vulkan pipeline cache: {}", t.toString());
		} finally {
			try {
				VK12.vkDestroyPipelineCache(vkDevice, handle, null);
			} catch (Throwable ignored) {}
		}
	}

	private static long createVkCache(VkDevice vkDevice, byte[] initialData) {
		ByteBuffer nativeData = null;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkPipelineCacheCreateInfo info = VkPipelineCacheCreateInfo.calloc(stack).sType$Default();
			if (initialData != null && initialData.length > 0) {
				nativeData = MemoryUtil.memAlloc(initialData.length);
				nativeData.put(initialData).flip();
				info.pInitialData(nativeData);
			}
			LongBuffer out = stack.callocLong(1);
			int res = VK12.vkCreatePipelineCache(vkDevice, info, null, out);
			if (res != VK12.VK_SUCCESS) {
				LOGGER.warn("vkCreatePipelineCache failed (VkResult={})", res);
				return 0L;
			}
			return out.get(0);
		} catch (Throwable t) {
			LOGGER.warn("vkCreatePipelineCache threw: {}", t.toString());
			return 0L;
		} finally {
			if (nativeData != null) {
				MemoryUtil.memFree(nativeData);
			}
		}
	}

	private static byte[] extractCacheBlob(VkDevice vkDevice, long handle) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			PointerBuffer pSize = stack.callocPointer(1);
			int res = VK12.vkGetPipelineCacheData(vkDevice, handle, pSize, null);
			if (res != VK12.VK_SUCCESS) {
				return null;
			}
			long size = pSize.get(0);
			if (size <= 0L || size > MAX_CACHE_FILE_BYTES) {
				return null;
			}
			ByteBuffer buf = MemoryUtil.memAlloc((int) size);
			try {
				res = VK12.vkGetPipelineCacheData(vkDevice, handle, pSize, buf);
				if (res != VK12.VK_SUCCESS) {
					return null;
				}
				int actual = (int) Math.min(size, pSize.get(0));
				byte[] out = new byte[actual];
				buf.limit(actual);
				buf.get(out);
				return out;
			} finally {
				MemoryUtil.memFree(buf);
			}
		}
	}

	private static Path cachePath() {
		return FabricLoader.getInstance().getGameDir().resolve("cache").resolve(CACHE_FILE_NAME);
	}

	private static byte[] readValidatedBlob(int vendorId, int deviceId, int driverVersion, byte[] uuid) {
		try {
			Path path = cachePath();
			if (!Files.isRegularFile(path)) {
				return null;
			}
			long fileSize = Files.size(path);
			if (fileSize <= HEADER_BYTES || fileSize > MAX_CACHE_FILE_BYTES + HEADER_BYTES) {
				return null;
			}
			byte[] raw = Files.readAllBytes(path);
			if (raw.length <= HEADER_BYTES) {
				return null;
			}
			ByteBuffer hdr = ByteBuffer.wrap(raw, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
			if (hdr.getLong() != MAGIC
				|| hdr.getInt() != vendorId
				|| hdr.getInt() != deviceId
				|| hdr.getInt() != driverVersion) {
				return null;
			}
			byte[] fileUuid = new byte[VK10.VK_UUID_SIZE];
			hdr.get(fileUuid);
			if (!Arrays.equals(fileUuid, uuid)) {
				return null;
			}
			return Arrays.copyOfRange(raw, HEADER_BYTES, raw.length);
		} catch (Throwable t) {
			LOGGER.debug("Ignoring unreadable Vulkan pipeline cache: {}", t.toString());
			return null;
		}
	}

	private static void writeValidatedBlob(int vendorId, int deviceId, int driverVersion, byte[] uuid, byte[] blob) {
		try {
			Path path = cachePath();
			Files.createDirectories(path.getParent());
			Path tmp = path.resolveSibling(CACHE_FILE_NAME + ".tmp");
			byte[] out = new byte[HEADER_BYTES + blob.length];
			ByteBuffer hdr = ByteBuffer.wrap(out, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
			hdr.putLong(MAGIC);
			hdr.putInt(vendorId);
			hdr.putInt(deviceId);
			hdr.putInt(driverVersion);
			hdr.put(uuid, 0, VK10.VK_UUID_SIZE);
			System.arraycopy(blob, 0, out, HEADER_BYTES, blob.length);
			Files.write(tmp, out);
			try {
				Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (Throwable ignored) {
				Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
			}
			LOGGER.info("Saved Vulkan pipeline cache ({} KB)", blob.length / 1024);
		} catch (Throwable t) {
			LOGGER.debug("Could not save Vulkan pipeline cache: {}", t.toString());
		}
	}
}
