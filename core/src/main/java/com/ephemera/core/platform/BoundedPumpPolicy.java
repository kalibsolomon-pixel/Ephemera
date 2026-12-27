package com.ephemera.core.platform;

/**
 * Pure-Java policy for Ephemera's bounded Win32 message pump during active grabbed gameplay with
 * off-thread raw mouse input enabled.
 *
 * <p>Drains non-{@code WM_MOUSEMOVE} messages in priority order (mouse buttons/wheel first, then
 * keyboard/system/window messages including {@code WM_NULL}, then high-range messages up to
 * {@code 0xFFFF}) up to a tight per-poll time and message budget so 4–8 kHz legacy
 * {@code WM_MOUSEMOVE} traffic cannot stall the render thread.
 *
 * <p>Key safety invariants:
 * <ul>
 *   <li>Rotates the starting range cyclically across buttons, low, and high ranges after any
 *       budget exit so keyboard releases and lifecycle messages can never starve behind slow
 *       button peeks, and only falls back to vanilla after sustained unbroken budget exits exceed
 *       {@link #DEFAULT_MAX_STARVATION_NS} (250 ms) so brief high-Hz bursts never cascade into an
 *       unbounded {@code glfwPollEvents()} stall.</li>
 *   <li>Peeks {@code RANGE_LOW} with {@code PM_NOREMOVE} first so pending {@code WM_MOUSEMOVE}
 *       messages are cleared BEFORE removing {@code VK_CONTROL}; {@code PeekMessageW(PM_REMOVE)}
 *       on {@code VK_CONTROL} is therefore the final retrieval before {@code DispatchMessageW},
 *       preserving Win32's thread-local {@code GetMessageTime()} for GLFW's AltGr detection.</li>
 *   <li>Checks for {@code WM_QUIT} on EVERY {@code PeekMessageW} call (including stale-move
 *       cleanup, since Windows delivers {@code WM_QUIT} regardless of message filter), reposts it
 *       via {@link Ops#repostQuit}, and hands off to vanilla immediately.</li>
 *   <li>Re-checks eligibility after every peek and dispatch (catching synchronous sent messages)
 *       and never drops a removed message.</li>
 * </ul>
 */
public final class BoundedPumpPolicy {
	public static final int WM_NULL = 0x0000;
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
	public static final int WM_KEYDOWN = 0x0100;
	public static final int WM_KEYUP = 0x0101;
	public static final int WM_SYSKEYDOWN = 0x0104;
	public static final int WM_SYSKEYUP = 0x0105;
	public static final int WM_SYSCOMMAND = 0x0112;
	public static final int WM_MOUSEMOVE = 0x0200;
	public static final int WM_BUTTON_MIN = 0x0201;
	public static final int WM_BUTTON_MAX = 0x020E;
	public static final int WM_CAPTURECHANGED = 0x0215;
	public static final int WM_DEVICECHANGE = 0x0219;
	public static final int WM_ENTERSIZEMOVE = 0x0231;
	public static final int WM_EXITSIZEMOVE = 0x0232;
	public static final int WM_DPICHANGED = 0x02E0;

	public static final long VK_CONTROL = 0x11L;

	public static final int RANGE_LOW_MIN = 0x0000;
	public static final int RANGE_LOW_MAX = 0x01FF;
	public static final int RANGE_HIGH_MIN = 0x020F;
	public static final int RANGE_HIGH_MAX = 0xFFFF;

	public static final long DEFAULT_MAX_BUDGET_NS = 300_000L;
	public static final int DEFAULT_MAX_MESSAGES = 64;
	public static final long DEFAULT_STALE_MOVE_CLEANUP_NS = 50_000_000L;
	public static final long DEFAULT_MAX_STARVATION_NS = 250_000_000L;
	private static final int MAX_ALTGR_MOVE_DRAINS = 4;

	public static final int DISCARD_NONE = 0;
	public static final int DISCARD_REMOVED = 1;
	public static final int DISCARD_WM_QUIT = 2;
	public static final int DISCARD_OTHER = 3;

	public static final int HANDOFF_NONE = 0;
	public static final int HANDOFF_INELIGIBLE = 1;
	public static final int HANDOFF_STUCK_MODIFIER = 2;
	public static final int HANDOFF_WM_QUIT = 3;
	public static final int HANDOFF_LIFECYCLE = 4;
	public static final int HANDOFF_WM_INPUT = 5;
	public static final int HANDOFF_LOST_ELIGIBILITY = 6;
	public static final int HANDOFF_BUDGET_STARVATION = 7;

	/** Win32 / GLFW operations injected by the platform adapter or unit tests. */
	public interface Ops {
		long nanoTime();

		boolean isEligible();

		boolean hasStuckModifierKey();

		/**
		 * Calls {@code PeekMessageW(msg, 0, filterMin, filterMax, PM_NOREMOVE)} without removing
		 * the message or updating Win32's {@code GetMessageTime()}. When returning {@code true},
		 * {@link #lastMessage()} and {@link #lastWParam()} reflect the peeked message.
		 */
		boolean peekNoRemove(int filterMin, int filterMax);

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

		/**
		 * Removes at most one queued {@code WM_MOUSEMOVE} using a separate message buffer so the
		 * primary {@code msg} slot is never clobbered. Because Windows delivers {@code WM_QUIT}
		 * regardless of filter, implementations MUST inspect the removed message: repost and return
		 * {@link #DISCARD_WM_QUIT} on {@code WM_QUIT}, return {@link #DISCARD_REMOVED} on
		 * {@code WM_MOUSEMOVE}, dispatch and return {@link #DISCARD_OTHER} on any unexpected ID,
		 * or return {@link #DISCARD_NONE} if no message was removed.
		 */
		int discardPendingMouseMove();
	}

	/** Zero-allocation reusable per-poll metrics container. */
	public static final class PollMetrics {
		public int messagesDispatched;
		public int slowestMessage;
		public int staleMovesRemoved;
		public long maxPeekNs;
		public long maxDispatchNs;
		public boolean budgetExhausted;
		public boolean handoffVanilla;
		public int handoffReason;

		public void reset() {
			messagesDispatched = 0;
			slowestMessage = -1;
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
	private final long maxStarvationNs;
	private long lastStaleMoveCleanupNs;
	private int nextStartRange;
	private long starvationStartNs;

	public BoundedPumpPolicy() {
		this(DEFAULT_MAX_BUDGET_NS, DEFAULT_MAX_MESSAGES, DEFAULT_STALE_MOVE_CLEANUP_NS, DEFAULT_MAX_STARVATION_NS);
	}

	public BoundedPumpPolicy(long maxBudgetNs, int maxMessages, long staleMoveCleanupIntervalNs) {
		this(maxBudgetNs, maxMessages, staleMoveCleanupIntervalNs, DEFAULT_MAX_STARVATION_NS);
	}

	public BoundedPumpPolicy(long maxBudgetNs, int maxMessages, long staleMoveCleanupIntervalNs, long maxStarvationNs) {
		this.maxBudgetNs = Math.max(1L, maxBudgetNs);
		this.maxMessages = Math.max(1, maxMessages);
		this.staleMoveCleanupIntervalNs = Math.max(1L, staleMoveCleanupIntervalNs);
		this.maxStarvationNs = Math.max(1L, maxStarvationNs);
	}

	public void reset() {
		lastStaleMoveCleanupNs = 0L;
		nextStartRange = 0;
		starvationStartNs = 0L;
	}

	/**
	 * Bound GLFW drains from the first eligible poll using the same unfiltered message order. Always finish
	 * dispatching a removed message, even if its peek alone used the budget. No filtered
	 * ranges can starve here, so a budget exit only schedules the next poll.
	 */
	public boolean pollOrdered(Ops ops, PollMetrics out) {
		out.reset();
		if (!ops.isEligible()) {
			out.handoff(HANDOFF_INELIGIBLE);
			return false;
		}
		if (ops.hasStuckModifierKey()) {
			out.handoff(HANDOFF_STUCK_MODIFIER);
			return false;
		}
		long start = ops.nanoTime();
		long before = start;
		while (true) {
			boolean got = ops.peekRemove(0, 0);
			long peekEnd = ops.nanoTime();
			int msg = got ? ops.lastMessage() : -1;
			long peekNs = peekEnd - before;
			if (peekNs > Math.max(out.maxPeekNs, out.maxDispatchNs)) out.slowestMessage = msg;
			out.maxPeekNs = Math.max(out.maxPeekNs, peekNs);
			if (!got) {
				// A synchronous sent message can change focus even on an empty peek.
				if (ops.isEligible()) return true;
				out.handoff(HANDOFF_LOST_ELIGIBILITY);
				return false;
			}
			if (msg == WM_QUIT) {
				ops.repostQuit(ops.lastWParam());
				out.handoff(HANDOFF_WM_QUIT);
				return false;
			}
			// No intervening PeekMessage before dispatch. GLFW needs GetMessageTime for AltGr.
			ops.dispatchLast();
			long dispatchNs = ops.nanoTime() - peekEnd;
			if (dispatchNs > Math.max(out.maxPeekNs, out.maxDispatchNs)) out.slowestMessage = msg;
			out.maxDispatchNs = Math.max(out.maxDispatchNs, dispatchNs);
			out.messagesDispatched++;
			if (msg == WM_INPUT || isLifecycleHandoffMessage(msg)) {
				out.handoff(msg == WM_INPUT ? HANDOFF_WM_INPUT : HANDOFF_LIFECYCLE);
				return false;
			}
			if (!ops.isEligible()) {
				out.handoff(HANDOFF_LOST_ELIGIBILITY);
				return false;
			}
			before = ops.nanoTime();
			if (out.messagesDispatched >= maxMessages || before - start >= maxBudgetNs) {
				out.budgetExhausted = true;
				return true;
			}
		}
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
			clearRotation();
			out.handoff(HANDOFF_INELIGIBLE);
			return false;
		}
		if (ops.hasStuckModifierKey()) {
			clearRotation();
			out.handoff(HANDOFF_STUCK_MODIFIER);
			return false;
		}

		long startNs = ops.nanoTime();
		long nowNs = startNs;
		boolean sawButton = false;
		int baseRange = nextStartRange;

		for (int step = 0; step < 3; step++) {
			int range = (baseRange + step) % 3;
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
				if ((step > 0 || out.messagesDispatched > 0)
					&& (out.messagesDispatched >= maxMessages || (nowNs - startNs) >= maxBudgetNs)) {
					out.budgetExhausted = true;
					if (starvationStartNs == 0L) {
						starvationStartNs = startNs;
					} else if ((nowNs - starvationStartNs) >= maxStarvationNs) {
						clearRotation();
						out.handoff(HANDOFF_BUDGET_STARVATION);
						return false;
					}
					// Advance starting priority cyclically across buttons, low, and high ranges so
					// every range receives a first peek within three polls even under continuous
					// flood, without handing high-Hz bursts off to unbounded vanilla glfwPollEvents().
					nextStartRange = (baseRange + 1) % 3;
					return true;
				}
				boolean got;
				if (range == 1) {
					// Peek RANGE_LOW without removing first so pending WM_MOUSEMOVE messages can be
					// drained BEFORE PeekMessageW(PM_REMOVE) retrieves VK_CONTROL. That guarantees
					// VK_CONTROL is the final PM_REMOVE before DispatchMessageW, preserving Win32's
					// thread-local GetMessageTime() for GLFW's AltGr detection (next.time == GetMessageTime()).
					long pn0 = nowNs;
					boolean hasLow = ops.peekNoRemove(min, max);
					nowNs = ops.nanoTime();
					long pnDur = nowNs - pn0;
					if (pnDur > out.maxPeekNs) {
						out.maxPeekNs = pnDur;
					}
					if (!hasLow) {
						if (!ops.isEligible()) {
							clearRotation();
							out.handoff(HANDOFF_LOST_ELIGIBILITY);
							return false;
						}
						break;
					}
					int peekedMsg = ops.lastMessage();
					long peekedWParam = ops.lastWParam();
					if (peekedMsg == WM_QUIT) {
						// Leave WM_QUIT untouched in the queue for vanilla glfwPollEvents().
						clearRotation();
						out.handoff(HANDOFF_WM_QUIT);
						return false;
					}
					if (isControlKeyMessage(peekedMsg, peekedWParam)) {
						for (int d = 0; d < MAX_ALTGR_MOVE_DRAINS; d++) {
							long m0 = nowNs;
							int discarded = ops.discardPendingMouseMove();
							nowNs = ops.nanoTime();
							long mDur = nowNs - m0;
							if (mDur > out.maxPeekNs) {
								out.maxPeekNs = mDur;
							}
							if (discarded == DISCARD_WM_QUIT) {
								clearRotation();
								out.handoff(HANDOFF_WM_QUIT);
								return false;
							}
							if (discarded == DISCARD_REMOVED) {
								out.staleMovesRemoved++;
							} else {
								break;
							}
						}
						if (!ops.isEligible()) {
							clearRotation();
							out.handoff(HANDOFF_LOST_ELIGIBILITY);
							return false;
						}
					}
				}
				long p0 = nowNs;
				got = ops.peekRemove(min, max);
				nowNs = ops.nanoTime();
				long pDur = nowNs - p0;
				if (pDur > out.maxPeekNs) {
					out.maxPeekNs = pDur;
				}

				if (!got) {
					// PeekMessageW can synchronously deliver sent messages (e.g. WM_KILLFOCUS/WM_SIZE)
					// even when returning false for posted messages.
					if (!ops.isEligible()) {
						clearRotation();
						out.handoff(HANDOFF_LOST_ELIGIBILITY);
						return false;
					}
					break;
				}

				int msg = ops.lastMessage();
				long wParam = ops.lastWParam();
				if (msg == WM_QUIT) {
					ops.repostQuit(wParam);
					clearRotation();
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
					clearRotation();
					out.handoff(HANDOFF_WM_INPUT);
					return false;
				}
				if (isLifecycleHandoffMessage(msg)) {
					clearRotation();
					out.handoff(HANDOFF_LIFECYCLE);
					return false;
				}
				if (!ops.isEligible()) {
					clearRotation();
					out.handoff(HANDOFF_LOST_ELIGIBILITY);
					return false;
				}
			}
		}

		clearRotation();

		// Periodically remove at most ONE stale WM_MOUSEMOVE without dispatching it so move state
		// does not linger between clicks while avoiding per-packet hit-testing/hook overhead.
		if ((sawButton || lastStaleMoveCleanupNs == 0L || (nowNs - lastStaleMoveCleanupNs) >= staleMoveCleanupIntervalNs)
			&& (nowNs - startNs) < maxBudgetNs) {
			lastStaleMoveCleanupNs = nowNs;
			long p0 = nowNs;
			int discarded = ops.discardPendingMouseMove();
			nowNs = ops.nanoTime();
			long pDur = nowNs - p0;
			if (pDur > out.maxPeekNs) {
				out.maxPeekNs = pDur;
			}
			if (discarded == DISCARD_WM_QUIT) {
				out.handoff(HANDOFF_WM_QUIT);
				return false;
			}
			if (discarded == DISCARD_REMOVED) {
				out.staleMovesRemoved++;
			}
			if (!ops.isEligible()) {
				out.handoff(HANDOFF_LOST_ELIGIBILITY);
				return false;
			}
		}

		return true;
	}

	private void clearRotation() {
		nextStartRange = 0;
		starvationStartNs = 0L;
	}

	public static boolean isControlKeyMessage(int msg, long wParam) {
		return wParam == VK_CONTROL
			&& (msg == WM_KEYDOWN || msg == WM_KEYUP || msg == WM_SYSKEYDOWN || msg == WM_SYSKEYUP);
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
			case HANDOFF_BUDGET_STARVATION -> "budget_starve";
			default -> "other(" + reason + ")";
		};
	}
}
