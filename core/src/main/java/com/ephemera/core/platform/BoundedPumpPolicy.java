package com.ephemera.core.platform;

/**
 * Pure-Java policy for Ephemera's bounded Win32 message pump during active grabbed gameplay with
 * off-thread raw mouse input enabled.
 *
 * <p>Drains non-{@code WM_MOUSEMOVE} messages in priority order (mouse buttons/wheel first, then
 * keyboard/system/window messages, then high-range messages) up to a tight per-poll time and
 * message budget so 4–8 kHz legacy {@code WM_MOUSEMOVE} traffic cannot stall the render thread.
 * Re-checks eligibility after every peek and dispatch (Win32 {@code PeekMessage} synchronously
 * delivers sent messages that can invoke window callbacks), preserves {@code WM_QUIT} via
 * {@link Ops#repostQuit}, never drops removed messages, and immediately hands off to vanilla
 * {@code glfwPollEvents()} on any lifecycle, focus, reclaim, stuck-modifier, or eligibility change.
 */
public final class BoundedPumpPolicy {
	public static final int WM_DESTROY = 0x0002;
	public static final int WM_MOVE = 0x0003;
	public static final int WM_SIZE = 0x0005;
	public static final int WM_ACTIVATE = 0x0006;
	public static final int WM_SETFOCUS = 0x0007;
	public static final int WM_KILLFOCUS = 0x0008;
	public static final int WM_CLOSE = 0x0010;
	public static final int WM_QUIT = 0x0012;
	public static final int WM_ACTIVATEAPP = 0x001C;
	public static final int WM_DISPLAYCHANGE = 0x007E;
	public static final int WM_INPUT_DEVICE_CHANGE = 0x00FE;
	public static final int WM_INPUT = 0x00FF;
	public static final int WM_SYSCOMMAND = 0x0112;
	public static final int WM_MOUSEMOVE = 0x0200;
	public static final int WM_BUTTON_MIN = 0x0201;
	public static final int WM_BUTTON_MAX = 0x020E;
	public static final int WM_CAPTURECHANGED = 0x0215;
	public static final int WM_DEVICECHANGE = 0x0219;
	public static final int WM_ENTERSIZEMOVE = 0x0231;
	public static final int WM_EXITSIZEMOVE = 0x0232;
	public static final int WM_DPICHANGED = 0x02E0;

	public static final int RANGE_LOW_MIN = 0x0001;
	public static final int RANGE_LOW_MAX = 0x01FF;
	public static final int RANGE_HIGH_MIN = 0x020F;
	public static final int RANGE_HIGH_MAX = 0xFFFFFFFF;

	public static final long DEFAULT_MAX_BUDGET_NS = 300_000L;
	public static final int DEFAULT_MAX_MESSAGES = 64;
	public static final long DEFAULT_STALE_MOVE_CLEANUP_NS = 50_000_000L;

	public static final int HANDOFF_NONE = 0;
	public static final int HANDOFF_INELIGIBLE = 1;
	public static final int HANDOFF_STUCK_MODIFIER = 2;
	public static final int HANDOFF_WM_QUIT = 3;
	public static final int HANDOFF_LIFECYCLE = 4;
	public static final int HANDOFF_WM_INPUT = 5;
	public static final int HANDOFF_LOST_ELIGIBILITY = 6;

	/** Win32 / GLFW operations injected by the platform adapter or unit tests. */
	public interface Ops {
		long nanoTime();

		boolean isEligible();

		boolean hasStuckModifierKey();

		/**
		 * Calls {@code PeekMessageW(msg, 0, filterMin, filterMax, PM_REMOVE)}.
		 * When returning {@code true}, {@link #lastMessage()} and {@link #lastWParam()} reflect
		 * the removed message until the next peek.
		 */
		boolean peekRemove(int filterMin, int filterMax);

		int lastMessage();

		long lastWParam();

		/** Runs {@code TranslateMessage} + {@code DispatchMessageW} for the last removed message. */
		void dispatchLast();

		/** Re-posts {@code WM_QUIT} via {@code PostQuitMessage} so vanilla GLFW observes shutdown. */
		void repostQuit(long exitCode);
	}

	/** Zero-allocation reusable per-poll metrics container. */
	public static final class PollMetrics {
		public int messagesDispatched;
		public int staleMovesRemoved;
		public long maxPeekNs;
		public long maxDispatchNs;
		public boolean budgetExhausted;
		public boolean handoffVanilla;
		public int handoffReason;

		public void reset() {
			messagesDispatched = 0;
			staleMovesRemoved = 0;
			maxPeekNs = 0L;
			maxDispatchNs = 0L;
			budgetExhausted = false;
			handoffVanilla = false;
			handoffReason = HANDOFF_NONE;
		}

		void handoff(int reason) {
			handoffVanilla = true;
			handoffReason = reason;
		}
	}

	private final long maxBudgetNs;
	private final int maxMessages;
	private final long staleMoveCleanupIntervalNs;
	private long lastStaleMoveCleanupNs;

	public BoundedPumpPolicy() {
		this(DEFAULT_MAX_BUDGET_NS, DEFAULT_MAX_MESSAGES, DEFAULT_STALE_MOVE_CLEANUP_NS);
	}

	public BoundedPumpPolicy(long maxBudgetNs, int maxMessages, long staleMoveCleanupIntervalNs) {
		this.maxBudgetNs = Math.max(1L, maxBudgetNs);
		this.maxMessages = Math.max(1, maxMessages);
		this.staleMoveCleanupIntervalNs = Math.max(1L, staleMoveCleanupIntervalNs);
	}

	public void reset() {
		lastStaleMoveCleanupNs = 0L;
	}

	/**
	 * Attempts a bounded non-{@code WM_MOUSEMOVE} poll.
	 *
	 * @return {@code true} if the bounded pump handled this poll cleanly (skip vanilla
	 *         {@code glfwPollEvents()}); {@code false} if the caller must run vanilla
	 *         {@code glfwPollEvents()} immediately in this same poll.
	 */
	public boolean poll(Ops ops, PollMetrics out) {
		out.reset();
		if (!ops.isEligible()) {
			out.handoff(HANDOFF_INELIGIBLE);
			return false;
		}
		if (ops.hasStuckModifierKey()) {
			out.handoff(HANDOFF_STUCK_MODIFIER);
			return false;
		}

		long startNs = ops.nanoTime();
		long nowNs = startNs;
		boolean sawButton = false;

		for (int range = 0; range < 3; range++) {
			int min;
			int max;
			if (range == 0) {
				min = WM_BUTTON_MIN;
				max = WM_BUTTON_MAX;
			} else if (range == 1) {
				min = RANGE_LOW_MIN;
				max = RANGE_LOW_MAX;
			} else {
				min = RANGE_HIGH_MIN;
				max = RANGE_HIGH_MAX;
			}

			while (true) {
				if ((range > 0 || out.messagesDispatched > 0)
					&& (out.messagesDispatched >= maxMessages || (nowNs - startNs) >= maxBudgetNs)) {
					out.budgetExhausted = true;
					return true;
				}
				long p0 = nowNs;
				boolean got = ops.peekRemove(min, max);
				nowNs = ops.nanoTime();
				long pDur = nowNs - p0;
				if (pDur > out.maxPeekNs) {
					out.maxPeekNs = pDur;
				}

				if (!got) {
					// PeekMessageW can synchronously deliver sent messages (e.g. WM_KILLFOCUS/WM_SIZE)
					// even when returning false for posted messages.
					if (!ops.isEligible()) {
						out.handoff(HANDOFF_LOST_ELIGIBILITY);
						return false;
					}
					break;
				}

				int msg = ops.lastMessage();
				if (msg == WM_QUIT) {
					ops.repostQuit(ops.lastWParam());
					out.handoff(HANDOFF_WM_QUIT);
					return false;
				}

				long d0 = nowNs;
				ops.dispatchLast();
				nowNs = ops.nanoTime();
				long dDur = nowNs - d0;
				if (dDur > out.maxDispatchNs) {
					out.maxDispatchNs = dDur;
				}
				out.messagesDispatched++;

				if (msg >= WM_BUTTON_MIN && msg <= WM_BUTTON_MAX) {
					sawButton = true;
				}
				if (msg == WM_INPUT) {
					out.handoff(HANDOFF_WM_INPUT);
					return false;
				}
				if (isLifecycleHandoffMessage(msg)) {
					out.handoff(HANDOFF_LIFECYCLE);
					return false;
				}
				if (!ops.isEligible()) {
					out.handoff(HANDOFF_LOST_ELIGIBILITY);
					return false;
				}
			}
		}

		// Periodically remove at most ONE stale WM_MOUSEMOVE without dispatching it so move state
		// does not linger between clicks while avoiding per-packet hit-testing/hook overhead.
		if ((sawButton || lastStaleMoveCleanupNs == 0L || (nowNs - lastStaleMoveCleanupNs) >= staleMoveCleanupIntervalNs)
			&& (nowNs - startNs) < maxBudgetNs) {
			lastStaleMoveCleanupNs = nowNs;
			long p0 = nowNs;
			boolean removedMove = ops.peekRemove(WM_MOUSEMOVE, WM_MOUSEMOVE);
			nowNs = ops.nanoTime();
			long pDur = nowNs - p0;
			if (pDur > out.maxPeekNs) {
				out.maxPeekNs = pDur;
			}
			if (removedMove) {
				out.staleMovesRemoved++;
			}
			if (!ops.isEligible()) {
				out.handoff(HANDOFF_LOST_ELIGIBILITY);
				return false;
			}
		}

		return true;
	}

	public static boolean isLifecycleHandoffMessage(int msg) {
		return switch (msg) {
			case WM_DESTROY,
				WM_MOVE,
				WM_SIZE,
				WM_ACTIVATE,
				WM_SETFOCUS,
				WM_KILLFOCUS,
				WM_CLOSE,
				WM_ACTIVATEAPP,
				WM_DISPLAYCHANGE,
				WM_INPUT_DEVICE_CHANGE,
				WM_SYSCOMMAND,
				WM_CAPTURECHANGED,
				WM_DEVICECHANGE,
				WM_ENTERSIZEMOVE,
				WM_EXITSIZEMOVE,
				WM_DPICHANGED -> true;
			default -> false;
		};
	}

	public static String handoffReasonName(int reason) {
		return switch (reason) {
			case HANDOFF_NONE -> "none";
			case HANDOFF_INELIGIBLE -> "ineligible";
			case HANDOFF_STUCK_MODIFIER -> "stuck_mod";
			case HANDOFF_WM_QUIT -> "wm_quit";
			case HANDOFF_LIFECYCLE -> "lifecycle";
			case HANDOFF_WM_INPUT -> "wm_input";
			case HANDOFF_LOST_ELIGIBILITY -> "lost_elig";
			default -> "other(" + reason + ")";
		};
	}
}
