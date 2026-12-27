package com.ephemera.core.platform;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Pure-Java parser for 64-bit Windows {@code GetRawInputBuffer} mouse packets.
 *
 * <p>Decodes packed {@code RAWINPUT} structures (24-byte {@code RAWINPUTHEADER} followed by
 * 24-byte {@code RAWMOUSE}, QWORD-aligned per Windows' {@code NEXTRAWINPUTBLOCK} macro) into
 * accumulated relative {@code (dx, dy)} deltas while detecting {@code MOUSE_MOVE_ABSOLUTE}
 * devices (tablets, remote desktops, virtual pointers) so the caller can fall back to vanilla.
 */
public final class Win32RawMouseParser {
	/** 64-bit Windows {@code sizeof(RAWINPUTHEADER)}. */
	public static final int HEADER_SIZE_X64 = 24;
	/** Minimum 64-bit Windows {@code RAWINPUT} size containing a {@code RAWMOUSE} payload. */
	public static final int MIN_MOUSE_RECORD_SIZE_X64 = 48;

	/** {@code RIM_TYPEMOUSE}. */
	public static final int RIM_TYPEMOUSE = 0;
	/** {@code MOUSE_MOVE_ABSOLUTE} bit in {@code RAWMOUSE.usFlags}. */
	public static final int MOUSE_MOVE_ABSOLUTE = 0x0001;

	private static final int OFF_TYPE = 0;
	private static final int OFF_SIZE = 4;
	private static final int OFF_US_FLAGS = HEADER_SIZE_X64;          // +24
	private static final int OFF_LAST_X = HEADER_SIZE_X64 + 12;       // +36
	private static final int OFF_LAST_Y = HEADER_SIZE_X64 + 16;       // +40

	private Win32RawMouseParser() {}

	/** Reusable zero-allocation output container for {@link #parseBuffer}. */
	public static final class BatchResult {
		// Store the part that can straddle a render sample. The common
		// one-packet read only needs the totals.
		static final int TAIL_SIZE = 16;
		private final int[] xs = new int[TAIL_SIZE];
		private final int[] ys = new int[TAIL_SIZE];
		public long dx;
		public long dy;
		public int mousePackets;
		public boolean sawAbsolute;
		private int motions;
		private int firstX, firstY;
		private double batchDirX, batchDirY;
		private double replayedDirX, replayedDirY;
		private boolean changedDirection;

		/**
		 * Replays this batch against the incoming turn state and stores the resulting decayed
		 * direction in {@link #replayedDirX()} / {@link #replayedDirY()}. For batches up to
		 * {@link #TAIL_SIZE} reports, seeded replay is authoritative and bit-for-bit identical to
		 * receiving each report individually, including post-reversal direction seeding.
		 */
		boolean replayDirection(double lastX, double lastY, double refDirX, double refDirY) {
			if (motions <= 0) {
				replayedDirX = refDirX;
				replayedDirY = refDirY;
				return false;
			}
			if (motions <= TAIL_SIZE) {
				double curLastX = lastX;
				double curLastY = lastY;
				double curDirX = refDirX;
				double curDirY = refDirY;
				boolean allSteady = true;
				for (int i = 0; i < motions; i++) {
					int rx = xs[i];
					int ry = ys[i];
					if (RawMouseResampler.continuesDirection(curLastX, curLastY, curDirX, curDirY, rx, ry)) {
						curDirX = RawMouseResampler.decayAxis(curDirX, rx);
						curDirY = RawMouseResampler.decayAxis(curDirY, ry);
					} else {
						allSteady = false;
						curDirX = rx;
						curDirY = ry;
					}
					curLastX = rx;
					curLastY = ry;
				}
				replayedDirX = curDirX;
				replayedDirY = curDirY;
				return allSteady;
			}
			replayedDirX = batchDirX;
			replayedDirY = batchDirY;
			if (changedDirection) {
				return false;
			}
			// Rare >TAIL_SIZE burst: verify batch entry and aggregate against incoming direction,
			// then replay the retained tail (internal prefix reversals already set changedDirection).
			if (!RawMouseResampler.continuesDirection(lastX, lastY, refDirX, refDirY, firstX, firstY)
				|| !RawMouseResampler.continuesDirection(lastX, lastY, refDirX, refDirY, dx, dy)) {
				return false;
			}
			int start = motions - TAIL_SIZE;
			double curDirX = RawMouseResampler.decayAxis(refDirX, firstX);
			double curDirY = RawMouseResampler.decayAxis(refDirY, firstY);
			double curLastX = firstX;
			double curLastY = firstY;
			for (int i = start; i < motions; i++) {
				int slot = i & (TAIL_SIZE - 1);
				int rx = xs[slot];
				int ry = ys[slot];
				if (!RawMouseResampler.continuesDirection(curLastX, curLastY, curDirX, curDirY, rx, ry)) {
					return false;
				}
				curLastX = rx;
				curLastY = ry;
				curDirX = RawMouseResampler.decayAxis(curDirX, rx);
				curDirY = RawMouseResampler.decayAxis(curDirY, ry);
			}
			return true;
		}

		double replayedDirX() {
			return replayedDirX;
		}

		double replayedDirY() {
			return replayedDirY;
		}

		double batchDirX() {
			return batchDirX;
		}

		double batchDirY() {
			return batchDirY;
		}

		public boolean hasMotion() {
			return motions > 0 || dx != 0 || dy != 0;
		}

		int motionCount() {
			return motions;
		}

		int xFromEnd(int index) {
			return xs[(motions - 1 - index) & (TAIL_SIZE - 1)];
		}

		int yFromEnd(int index) {
			return ys[(motions - 1 - index) & (TAIL_SIZE - 1)];
		}

		public void reset() {
			this.dx = 0L;
			this.dy = 0L;
			this.mousePackets = 0;
			this.sawAbsolute = false;
			this.motions = 0;
			this.batchDirX = 0.0;
			this.batchDirY = 0.0;
			this.replayedDirX = 0.0;
			this.replayedDirY = 0.0;
			changedDirection = false;
		}
	}

	/**
	 * Parses up to {@code recordCount} packed x64 {@code RAWINPUT} records from {@code buf}
	 * starting at offset 0 up to {@code byteLength} bytes.
	 *
	 * @param buf         little-endian buffer filled by {@code GetRawInputBuffer}
	 * @param byteLength  valid byte length reported in {@code cbSize}
	 * @param recordCount record count returned by {@code GetRawInputBuffer}
	 * @param out         reusable destination populated with summed deltas and flags
	 */
	public static void parseBuffer(ByteBuffer buf, int byteLength, int recordCount, BatchResult out) {
		parseBuffer(buf, byteLength, recordCount, out, true);
	}

	/** Direct input needs only the sums. Retain the motion tail only for resampling. */
	public static void parseBuffer(ByteBuffer buf, int byteLength, int recordCount, BatchResult out,
								   boolean retainMotion) {
		out.reset();
		if (buf == null || recordCount <= 0 || byteLength < HEADER_SIZE_X64) {
			return;
		}
		int limit = Math.min(byteLength, buf.capacity());
		ByteOrder prevOrder = buf.order();
		if (prevOrder != ByteOrder.LITTLE_ENDIAN) {
			buf.order(ByteOrder.LITTLE_ENDIAN);
		}
		try {
			int offset = 0;
			for (int i = 0; i < recordCount; i++) {
				if (offset < 0 || offset + HEADER_SIZE_X64 > limit) {
					break;
				}
				int dwType = buf.getInt(offset + OFF_TYPE);
				int dwSize = buf.getInt(offset + OFF_SIZE);
				if (dwSize < HEADER_SIZE_X64 || offset + dwSize > limit) {
					break;
				}
				if (dwType == RIM_TYPEMOUSE && dwSize >= MIN_MOUSE_RECORD_SIZE_X64) {
					int usFlags = buf.getShort(offset + OFF_US_FLAGS) & 0xFFFF;
					if ((usFlags & MOUSE_MOVE_ABSOLUTE) != 0) {
						out.sawAbsolute = true;
						return;
					}
					int lLastX = buf.getInt(offset + OFF_LAST_X);
					int lLastY = buf.getInt(offset + OFF_LAST_Y);
					if (retainMotion && (lLastX | lLastY) != 0) {
						if (recordCount > 1) {
							// Check direction before the ring wraps. An earlier reversal
							// must still release the previous frame's fractional motion.
							if (out.motions == 0) {
								out.firstX = lLastX;
								out.firstY = lLastY;
								out.batchDirX = lLastX;
								out.batchDirY = lLastY;
							} else {
								if (!RawMouseResampler.continuesDirection(
										out.xFromEnd(0), out.yFromEnd(0), out.batchDirX, out.batchDirY, lLastX, lLastY)) {
									out.changedDirection = true;
									out.batchDirX = lLastX;
									out.batchDirY = lLastY;
								} else {
									out.batchDirX = RawMouseResampler.decayAxis(out.batchDirX, lLastX);
									out.batchDirY = RawMouseResampler.decayAxis(out.batchDirY, lLastY);
								}
							}
							int slot = out.motions & (BatchResult.TAIL_SIZE - 1);
							out.xs[slot] = lLastX;
							out.ys[slot] = lLastY;
						} else {
							out.firstX = lLastX;
							out.firstY = lLastY;
							out.batchDirX = lLastX;
							out.batchDirY = lLastY;
						}
						out.motions++;
					}
					out.dx += lLastX;
					out.dy += lLastY;
					out.mousePackets++;
				}
				// NEXTRAWINPUTBLOCK on x64 rounds up to an 8-byte (QWORD) boundary.
				int next = (offset + dwSize + 7) & ~7;
				if (next <= offset) {
					break;
				}
				offset = next;
			}
		} finally {
			if (prevOrder != ByteOrder.LITTLE_ENDIAN) {
				buf.order(prevOrder);
			}
		}
	}
}
