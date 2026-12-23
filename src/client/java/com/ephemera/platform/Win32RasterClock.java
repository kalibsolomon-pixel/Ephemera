package com.ephemera.platform;

import com.ephemera.core.pacing.RefreshLock;
import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.windows.WindowsLibrary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads which line the game's own monitor is drawing (about 4 us per call). DWM's composition
 * timing is no substitute: with mixed refresh rates it can describe another monitor.
 * Render thread only. Anything unexpected turns it off for that monitor.
 */
public final class Win32RasterClock {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/Win32Display");
	private static final boolean ALLOWED = Win32DisplayRuntime.IS_WINDOWS
		&& !"false".equalsIgnoreCase(System.getProperty("ephemera.pacer.refreshLock"));
	private static final long MONITOR_POLL_NS = 1_000_000_000L;
	private static final int MONITOR_DEFAULTTONEAREST = 2;

	// MONITORINFOEXW
	private static final int INFO_SIZE = 104;
	private static final int INFO_RECT = 4;
	private static final int INFO_DEVICE = 40;
	private static final int DEVICE_BYTES = 64;
	// D3DKMT_OPENADAPTERFROMGDIDISPLAYNAME starts with the same 32 characters
	private static final int OPEN_ADAPTER = 64;
	private static final int OPEN_SOURCE = 76;
	private static final int OPEN_SIZE = 80;
	// D3DKMT_GETSCANLINE
	private static final int SCAN_SOURCE = 4;
	private static final int SCAN_IN_VBLANK = 8;
	private static final int SCAN_LINE = 12;

	private static boolean loaded;
	private static WindowsLibrary user32;
	private static WindowsLibrary gdi32;
	private static long pGetActiveWindow;
	private static long pMonitorFromWindow;
	private static long pGetMonitorInfo;
	private static long pOpenAdapter;
	private static long pCloseAdapter;
	private static long pGetScanLine;

	/** INFO, then OPEN, then SCAN; kept for the life of the game. */
	private static long scratch;
	private static long monitor;
	private static long monitorCheckedNs;
	private static boolean usable;
	private static int adapter;
	private static int height;
	private static int visibleEnd;
	private static int totalLines;

	private Win32RasterClock() {}

	/** Feeds one raster position to {@code lock}. Resets it when the window changed monitors. */
	public static void sample(RefreshLock lock, int refreshHz) {
		if (!ALLOWED || !load()) return;
		try {
			long before = System.nanoTime();
			if (monitorCheckedNs == 0L || before - monitorCheckedNs > MONITOR_POLL_NS) {
				monitorCheckedNs = before;
				if (selectMonitor()) lock.reset();
				before = System.nanoTime();
			}
			if (!usable) return;
			long scan = scratch + INFO_SIZE + OPEN_SIZE;
			int status = JNI.invokePI(scan, pGetScanLine);
			long after = System.nanoTime();
			if (status != 0) {
				// Mode change or driver restart: open the adapter again at the next monitor check.
				close();
				monitor = 0L;
				return;
			}
			int line = MemoryUtil.memGetInt(scan + SCAN_LINE);
			boolean blank = MemoryUtil.memGetByte(scan + SCAN_IN_VBLANK) != 0;
			if (line < 0 || line > height * 1.5) {
				// A panel mounted on its side scans across the picture.
				usable = false;
				return;
			}
			// Radeon counts from the sync pulse: 1440 visible lines end at 1486. Learn both ends.
			totalLines = Math.max(totalLines, line + 1);
			if (blank) return;
			visibleEnd = Math.max(visibleEnd, line + 1);
			// A preempted read has no usable time.
			if (after - before > 100_000L) return;
			lock.observe(before + (after - before) / 2, (double) (visibleEnd - line) / totalLines, refreshHz);
		} catch (Throwable t) {
			usable = false;
			LOGGER.debug("Raster position unavailable: {}", t.toString());
		}
	}

	private static boolean load() {
		if (loaded) return scratch != 0L;
		loaded = true;
		try {
			user32 = new WindowsLibrary("user32");
			gdi32 = new WindowsLibrary("gdi32");
			pGetActiveWindow = user32.getFunctionAddress("GetActiveWindow");
			pMonitorFromWindow = user32.getFunctionAddress("MonitorFromWindow");
			pGetMonitorInfo = user32.getFunctionAddress("GetMonitorInfoW");
			pOpenAdapter = gdi32.getFunctionAddress("D3DKMTOpenAdapterFromGdiDisplayName");
			pCloseAdapter = gdi32.getFunctionAddress("D3DKMTCloseAdapter");
			pGetScanLine = gdi32.getFunctionAddress("D3DKMTGetScanLine");
			if (pGetActiveWindow != 0L && pMonitorFromWindow != 0L && pGetMonitorInfo != 0L
					&& pOpenAdapter != 0L && pCloseAdapter != 0L && pGetScanLine != 0L) {
				scratch = MemoryUtil.nmemCallocChecked(1, INFO_SIZE + OPEN_SIZE + 16);
			}
		} catch (Throwable t) {
			LOGGER.debug("Raster position functions unavailable: {}", t.toString());
		}
		return scratch != 0L;
	}

	/** Returns true if the readings now come from another monitor or mode. */
	private static boolean selectMonitor() {
		// The render thread owns the game window, so this is never another program's.
		long window = JNI.invokeP(pGetActiveWindow);
		if (window == 0L) return false;
		long current = JNI.invokePP(window, MONITOR_DEFAULTTONEAREST, pMonitorFromWindow);
		long info = scratch;
		MemoryUtil.memPutInt(info, INFO_SIZE);
		if (current == 0L || JNI.invokePPI(current, info, pGetMonitorInfo) == 0) return false;
		int width = MemoryUtil.memGetInt(info + INFO_RECT + 8) - MemoryUtil.memGetInt(info + INFO_RECT);
		int lines = MemoryUtil.memGetInt(info + INFO_RECT + 12) - MemoryUtil.memGetInt(info + INFO_RECT + 4);
		if (current == monitor && lines == height) return false;
		close();
		monitor = current;
		height = lines;
		visibleEnd = totalLines = lines;
		if (lines <= 0 || width < lines) return true;
		long open = info + INFO_SIZE;
		MemoryUtil.memCopy(info + INFO_DEVICE, open, DEVICE_BYTES);
		if (JNI.invokePI(open, pOpenAdapter) != 0) return true;
		adapter = MemoryUtil.memGetInt(open + OPEN_ADAPTER);
		long scan = open + OPEN_SIZE;
		MemoryUtil.memPutInt(scan, adapter);
		MemoryUtil.memPutInt(scan + SCAN_SOURCE, MemoryUtil.memGetInt(open + OPEN_SOURCE));
		usable = true;
		return true;
	}

	private static void close() {
		usable = false;
		if (adapter == 0) return;
		long scan = scratch + INFO_SIZE + OPEN_SIZE;
		// D3DKMT_CLOSEADAPTER is just the handle.
		MemoryUtil.memPutInt(scan, adapter);
		adapter = 0;
		JNI.invokePI(scan, pCloseAdapter);
	}
}
