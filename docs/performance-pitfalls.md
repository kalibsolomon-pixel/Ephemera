# Performance, Pacing, and Stability Pitfalls

This guide documents real regressions, subtle driver/OS traps, and compatibility bugs encountered while optimizing Ephemera across Minecraft `1.21.11`, `26.1.2`, `26.2`, `26.3`, `26.4`, and `26.4.1`. Consult it before designing or reviewing any FPS, pacing, presentation, input, or threading optimization.

---

## 1. Core Principle: Smoothness Beats Headline FPS

Average FPS alone is an unreliable proxy for how Minecraft feels in live gameplay—especially in high-speed PvP duels.

- **Never optimize average FPS at the expense of pacing or correctness.** A build running at 3,000 FPS with a deep GPU queue, bursty presentation, or periodic 10–30 ms stalls feels noticeably worse than 2,700 FPS with flat frame times and low camera step error.
- **Always evaluate the full distribution:** track `Avg FPS`, `1% Low`, `0.1% Low`, `p99`, `max`, frames `> 1 ms` / `> 2 ms`, camera step error `p99`, `mouseSampleToCompletion`, and loaded chunk counts (`loadedChunksEnd`).
- **Interleave A/B runs when gains are tight (`< 5%`).** Single runs easily swing 3–5% from thermal boost or background OS activity.

---

## 2. Presentation, Swapchains, & DXGI Flip-Model

### 26.2 release decision

Leave both presentation overrides unset in launcher profiles. The OpenGL presenter checks the active Windows GL vendor and renderer. Recognized Radeon RX 6000, 7000 and 9000 series GPUs default to DXGI on eligible frames. Integrated, older, unknown and non-AMD renderers retain native presentation. Use `-Dephemera.gl.dxgiPresent=false` or `-Dephemera.vulkan.dxgiPresent=false` and restart to force native presentation for that backend.

- **OpenGL** uses the existing uncapped gameplay, window mode, capture, driver capability and adapter LUID checks. A separate present worker can overlap a blocking swap with CPU work. Earlier Windows AMD mouse-flick runs benefited with comparable chunk counts. Streaming runs differed in chunk progress, and the extra copy and worker can compete for bandwidth and CPU time on integrated graphics.
- **Vulkan** defaults to the guarded automatic path. A prior 1440p borderless session on the RX 9070 XT logged a present stall, a backpressure timeout and then `VK_ERROR_DEVICE_LOST`. The sequence does not establish the cause. Preserve the persistent fallback and keep release validation separate from the playtest decision. Do not deliberately reproduce a watchdog reset on a player's desktop.
- **Reconsider each backend separately** after matched, order-balanced native and DXGI runs at 720p and 1440p. Require equivalent chunk loading, repeatable frame-time and input benefits, and clean resize, focus, cap, capture and shutdown tests on the proposed hardware. A faster submission loop alone is insufficient.

#### 26.2 Windows OpenGL playtest

The 26.2 test profile uses `-Dephemera.gl.dxgiPresent=true` to try DXGI immediately on eligible AMD frames. Remove it when verifying the hardware default. Ordered input polling still requires buffered raw input. Other vendors require the explicit `force` override.

The optional 26.2 setting `-Dephemera.gl.dxgiPresent=auto` starts on native WGL. After two seconds of eligible gameplay, three isolated native swaps of at least 8 ms within five seconds qualify the next eligible frame. Each needs 32 preceding frames under 2 ms. An eligibility gap, a real handoff to native or a new surface configuration restarts sampling. Long-distance native pacing stays enabled. If it resolves the stalls first, auto stays on WGL. The existing live blockers and transient ownership rules still apply. Vulkan does not use this trial.

On OpenGL a slow-frame streak still tightens the render queue immediately. The worker may defer lowering the D3D latency limit for up to 32 presents while older copies are outstanding. `queue` and `latency` describe the first stall sample. `pendingGlAfter` counts GL frames still awaiting publication after the wait. The D3D fence only confirms copy completion. Compare with `-Dephemera.gl.dxgiPresent=false` on the same scene. Include a run with PresentMon and Radeon overlays closed.

On the DXGI path, a deferred AMD frame retirement checks the submit fence once without flushing. Only a timeout requires a single flushing driver wait. Never rotate transient memory until completion. A slow frame's `glWait` reports submit depth and whether the wait was deferred. On the new path, `probe` measures the initial check and `block` includes the driver's flush and wait. A long block alone cannot distinguish driver overhead from a late GPU.

### 2.1 Mid-frame DXGI ↔ WSI handoffs (Alt-Tab / Unpause / Server-Transfer Freezes)
- **Pitfall:** Returning window focus or unpausing during Stage 1 frame-head sleep/poll can flip `isTransientDxgiState(mc)` to `false` mid-frame while `frameUncappedThroughput` was sampled earlier as capped. Without latching, the presenter drops DXGI ownership for a single frame, hands back to native Vulkan WSI, and triggers a 0.5–1.8 s acquire/present stall.
- **Guardrail:** Latch `frameStartedTransient` at `onFrameHead` *before* Stage 1 sleep/poll (`EphemeraPacerRuntime`). Keep DXGI sticky across transient transitions (pause, loading, disconnect, `ServerReconfigScreen`, unfocused), while always letting **live blockers** (`VSync`, active user FPS cap, window minimize, capture tools, native NVIDIA Reflex) override immediately. Never allow the latch to trigger a *fresh* DXGI entry when paused or capped.

### 2.2 Never pump Win32 messages inside mid-frame waits
- **Pitfall:** Calling `PeekMessage` inside a backpressure or worker-join wait dispatches *sent* Win32 messages (`WM_SIZE`, `WM_KILLFOCUS`) synchronously to GLFW's window procedure mid-frame. On 1.21.11/26.1.2 this can invoke `RenderTarget.resize()` and delete the active GL texture right before `GlDxgiAsyncPresenter` blits it; on 26.2 it can lose `windowSurfaceNeedsReconfiguring`.
- **Guardrail:** Never pump Win32 messages from presentation waits. Use bounded `Thread.join(...)` / `LockSupport.parkNanos(...)` only.

### 2.3 Stale OpenGL source bindings on same-ID texture recreation
- **Pitfall:** `RenderTarget.resize()` destroys and recreates OpenGL textures; drivers routinely reuse the same integer GL texture name. Caching FBO attachments by `int glColorTexId` leaves the source FBO attached to an orphaned texture, producing a frozen or black frame.
- **Guardrail:** Key FBO attachment caches on `GlTexture` object identity, and explicitly invalidate cached bindings on resize and level reset (`GlDxgiAsyncPresenter.invalidateSourceBinding()`).

### 2.4 Tune Vulkan and OpenGL DXGI queues separately
- **Pitfall:** Assuming both graphics APIs want identical DXGI queue/latency parameters. In controlled 26.2 testing, Vulkan DXGI paced dramatically smoother with tight settings (`maxQ=2, maxLat=2, sigInt=1, signalBeforePresent=true, workerTimeline=true`), whereas applying those same tight settings to OpenGL *hurt* OpenGL 1% lows (`1,143 -> 986 FPS`) because OpenGL blits after render and benefits from deeper batching (`maxQ=5, maxLat=6, sigInt=2, signalBeforePresent=false`).
- **Guardrail:** Keep backend defaults independent in `Win32DxgiFlipCore` and validate every tuning change on both backends separately.

#### Experimental Vulkan fence recovery

Playtest 13 keeps per-frame pre-Present signals in steady state. On the Vulkan worker timeline path with at least eight slots, two Signal calls lasting at least 5 ms within 5 seconds open a two-second recovery window. An odd copy can share the next even fence only if that frame is already queued. Every frame still waits for Vulkan, copies and presents. The render thread must see a completed fence value at least as large as the previous occupant's sequence before slot reuse. An idle tail, quiesce or stalled Vulkan wait must still flush pending signals. A failed flush stops the worker.

Use `-Dephemera.vulkan.dxgiSignalRecovery=false` to isolate this change. Explicit signal interval or ordering overrides also disable recovery. `vkPairsTotal` counts deferred odd signals over the presenter's lifetime. Evaluate total time across SIGNAL, PRESENT and queue waits together. The driver may move the same stall to the next operation.

### 2.5 Stranded Vulkan swapchain images and legacy OpenGL unbounded queues
- **Pitfall (Vulkan):** Draining pre-acquired WSI semaphores without tracking/retiring their image indices leaks swapchain images back to the driver until `vkAcquireNextImageKHR` blocks for its 5 s timeout and crashes.
- **Guardrail (Vulkan):** Track acquired semaphore indices explicitly, submit a bounded fence-waited drain on takeover, and invalidate the swapchain whenever drain fails or consumes all spare images (`imageCount - minImageCount`).
- **Pitfall (Legacy OpenGL 1.21.11 / 26.1.2):** Suppressing `glfwSwapBuffers` removes the driver's implicit in-flight frame cap.
- **Guardrail (Legacy OpenGL):** Maintain an explicit bounded GL sync fence ring (`LegacyGlDxgiBridge.retireOldestFenceBeforeBlit()`) and drain/delete fences before falling back to native swaps or closing the window.
- **Guardrail (Both):** Always hide the DXGI child HWND on the render thread and disarm deferred show *before* draining or performing any native WSI/WGL swap so the child window never covers native output.

### 2.6 Don't split DXGI backpressure across a short pre-input wait ceiling
- **Pitfall:** Setting `PRE_INPUT_SLOT_WAIT_MAX_NS` too short (e.g. `6 ms`) causes `awaitSlotBeforeInput` to give up mid-stall; Minecraft then polls input, advances `DeltaTracker`, and renders the frame before hitting the remaining `5–35 ms` stall inside `prepareFrame()` (`acq`). That does *not* shorten the freeze and makes the presented frame's aim/animation `10–40 ms` stale.
- **Guardrail:** Keep the accounted pre-input wait budget long enough to absorb typical backpressure stalls (`25 ms` default, configurable via `-Dephemera.vulkan.dxgiPreInputMaxMs`, with each spin check clamped to `10 ms` so OS sleeps cannot spuriously abort it) while staying bounded well below DWM message-pump deadlock windows, and sample the live DXGI worker phase (`IDLE/VK_WAIT/COPY/SIGNAL/LATENCY/PRESENT`) *during* the wait rather than after recovery.

### 2.7 Watch for Vulkan DXGI long/short frame alternation (`-0.60` lag-1 correlation)
- **Pitfall:** Even with smooth mean FPS, DXGI `Present()` backpressure at `maxQ=2/maxLat=2` can alternate a ~0.70 ms Present-blocked frame with a ~0.14 ms catch-up frame (`-0.60` lag-1 correlation), increasing camera step p99 error compared to OpenGL DXGI (`-0.17` lag-1).
- **Dead-end tested & removed:** Synchronous render-thread GPU pacing (`dxgiPaceGpu=vk|d3d`, waiting on the prior Vulkan/D3D11 fence before `pollEvents()`) serialized CPU and GPU, cutting 1440p average FPS by **40–46%**, and was removed.
- **Guardrail:** Never alter default Vulkan DXGI pacing blindly. Any opt-in catch-up smoothing experiment (`-Dephemera.vulkan.dxgiCatchupSmoothUs=<us>`, `-Dephemera.vulkan.dxgiCatchupRatio16=<8..15>`, default OFF) must be evaluated in order-balanced quiet-PC A/B runs across **both** GPU/present-bound (`1440p`) and CPU-bound (`720p`) workloads with identical diagnostics and raw frame-time series (`-Dephemera.bench.rawFrames=true`): ungated pre-input spin is absorbed at 1440p where the present worker is saturated, but 40–96% of it becomes unabsorbed frame time at 720p (`-3.7%` to `-6.4%` Avg FPS). Do not promote default ON without a verified free-spin / queue-wait-credit gate and multi-round 10-scene validation.

### 2.8 Check Mailbox cadence on Windows NVIDIA laptops
- The G14's RTX 4060 Laptop on a 120 Hz hybrid display sometimes delivered alternating short and long frames at about 239 FPS with Vulkan Mailbox. Disabling Reflex did not resolve it. Check camera step error and sample-to-completion p99 alongside the frame intervals.
- Check only focused, uncapped gameplay outside exclusive fullscreen, capture and DXGI presentation. Require two consecutive one-second windows each within 2% of twice the refresh rate, with at least 55% of adjacent intervals crossing from below one third to above two thirds of a refresh period or vice versa. Evenly spaced frames at twice refresh are fine.
- Never force a swapchain rebuild during gameplay to switch modes. That caused a 138 ms frame on the G14. Use `VK_KHR_swapchain_maintenance1` only if the actual surface supports FIFO, Mailbox and Immediate together and the swapchain fits all three modes. Create with FIFO as the compatibility base and select Mailbox from the first present. Keep the mode with the queued image and preserve Reflex present IDs. With fixed-mode drivers, defer the rebuild until pause, the title screen or a natural reconfiguration.
- Detection turns off **Prefer Mailbox** in memory once per session. Switching it back on takes priority. Immediate can tear. Use `-Dephemera.vulkan.autoMailbox=false` for a control or `-Dephemera.vulkan.dynamicMailbox=false` to test fixed-mode recovery. Check the switch timestamp, the worst frame and the 0.1% low, including warmup. Compare healthy and locked launches separately.
- For a separate G14 DXGI trial, use `-Dephemera.gl.dxgiPresent=force` on OpenGL or `-Dephemera.vulkan.dxgiPresent=force -Dephemera.vulkan.nvLowLatency=false` on Vulkan. Verify the NVIDIA device and the enabled presenter in the log. The Vulkan control must also disable native Reflex. Keep these overrides out of normal profiles. The G14 saw lower 0.1% lows on both backends at both resolutions.
- **NVIDIA 1,024-submission presentless housekeeping (`nvoglv64.dll`):** On RTX 4060 Laptop (driver 610.88), running DXGI without native driver presents triggers a ~2.5–3.5 ms synchronous CPU housekeeping stall (~11M render-thread cycles) every ~1,024 submissions on both Vulkan (exact period 1,024 at 1 submit/frame, halving to 512 with +1 real 4-byte `vkCmdFillBuffer` submit/frame; unaffected by a 16-slot `VkFence` ring or null D3D11 Copy/Present) and OpenGL (steady period ~203 frames = `1024/5`, shifting to exact 170 = `1024/6` with +1 `glClear` + `glFlush`/frame; stalling inside `glClientWaitSync` and `glGetSynciv`).
  - **Vulkan opt-in mitigation (`-Dephemera.vulkan.nvDxgiHeartbeat=true`):** Presenting a hidden, unshown 1×1 `VK_PRESENT_MODE_IMMEDIATE_KHR` swapchain every 512 accepted graphics submissions with independent acquire, submit, and `VK_KHR_swapchain_maintenance1` per-image presentation fences suppresses the recurring 1,024-submission signature to the observed noise floor on driver 610.88 (~180–230 µs per beat, ~0.05% frame-time cost). Keep it opt-in and strictly gated to Windows discrete NVIDIA (`0x10DE`) with `VK_KHR_swapchain_maintenance1` enabled; warm up swapchain images during init, never route heartbeat present through `VulkanSubmitGuard`, track acquire/submit/present fences independently, and never destroy handles with unproven fences. Opt-in `-Dephemera.vulkan.nvDxgiPreInRetire=true` pairs NVIDIA Q3/L3 (<= 1440p) with a shared-25 ms pre-input encoder retirement wait while leaving AMD Radeon RX strictly at Q2/L2 and falling back to backlog hysteresis in low-FPS mode.
  - **Compare hybrid and dGPU-only (MUX) display modes separately.** In hybrid mode the G14's 1440p runs flattened near 880 FPS regardless of scene, consistent with the cross-adapter copy. With the panel on the NVIDIA GPU that plateau disappeared. The pre-input retirement poll is 600 µs up to 921,600 pixels and 1,200 µs above, then a bounded driver wait. Before enabling NVIDIA Vulkan DXGI by default, resolve the isolated 15–24 ms render-thread stall seen in 3 of 3 MUX-mode 1440p DXGI camera pans (0 of 2 native) and re-check streamed chunk counts: `chunk_flight_load` was 7–11% lower with DXGI, while the paced `flight` suite was within 1.2%.
  - **OpenGL stop rule on NVIDIA:** Keep Windows NVIDIA OpenGL on stock WGL by default (preserving Radeon RX DXGI defaults unchanged). Hidden 1×1 WGL `SwapBuffers` heartbeats reset the 203-frame counter, but on Optimus even a `CS_OWNDC` hidden window with persistent DC binding (`0` per-beat `wglMakeCurrent`) still costs 1.2–3.6 ms per beat (synchronously in `SwapBuffers` or asynchronously on the next `glClientWaitSync`), keeping 720p 1% lows at 293–332 FPS vs WGL's 409 FPS. Do not reopen NVIDIA OpenGL DXGI work (including `WGL_NV_DX_interop2`) unless a driver update eliminates the 1,024-submission cliff or exposes an inexpensive housekeeping boundary.
- NVIDIA OpenGL needs a zero size for dedicated D3D11 image imports on this system. The original tightly packed byte count failed at 1080 × 720 and silently left the benchmark using WGL. Check the GPU instancing log too. The NVIDIA compiler rejected `packed` as a GLSL parameter name and dropped model pipelines to CPU rendering.

### 2.9 Compare uncapped queue timing with the same present mode

- Windows RTX 4060 Laptop GPUs can use the submission timeline in uncapped foreground Vulkan Immediate gameplay with Reflex and the throughput queue enabled. Limit this to swapchains of at most 3,686,400 pixels (2560 × 1440). Only use the existing fourth submit slot after a sustained run of fast frames. At up to 921,600 pixels, enter below an 800 µs smoothed frame interval and return to three slots at 920 µs. Larger surfaces use 1,270 and 1,360 µs. Reset on a 4 ms gap or a change of pacing owner. Ramp depth by at most one when entering. Bound active polling to 190 µs for smaller surfaces and skip it below a 420 µs mean interval. Above 921,600 pixels, retain driver Reflex for up to 15 seconds after the first eligible gameplay frame. Hand off earlier only if 128 frame intervals average below 1,360 µs. Early camera pans showed longer input p99 with immediate timeline pacing. Avoid restarting this warm-up on pause or swapchain recreation. Then use measured submission intervals to place input closer to rendering. The fixed wait alone increased 1440p p99 input time. Bound extra time by the actual wait on the older frame, 700 µs, and the next 20 Hz tick deadline minus 250 µs, end it on GPU completion, and discard stale estimates (including any retirement wait exceeding 2.5 ms or timing out against the 25 ms pre-input retirement ceiling). Force native Reflex with `-Dephemera.vulkan.nvLowLatency=true`. Setting it to `false` disables the extension entirely, including Boost.
- Wait for the older of two outstanding submissions before mouse input. Keep the normal retirement check on submit, even after an early timeout. This is the same ring slot the GPU must retire during the frame. Keep the native swapchain capability separate from per-frame ownership so DXGI eligibility and queued present IDs remain stable. Restore driver control on pause, focus loss, capture, FPS caps, VSync, and Ultra. Check both the GPU-bound camera pan and streaming workloads, including 0.1% lows and input timing. Exclude any Mailbox unlock from the performance comparison.

---

## 3. Vulkan Synchronization, Failure Recovery, & Shutdown Lifetimes

### Vulkan DXGI backpressure and device loss

Unset and `-Dephemera.vulkan.dxgiPresent=auto` use identical selection for discrete AMD Radeon RX 6000, 7000 and 9000 adapters. The presenter checks the actual Vulkan adapter, LUID and import support before attempting DXGI. It creates `config/ephemera-vk-auto-v1-<device>-<driver>.pending` before opening shared resources. Clean teardown removes the owned marker. A failed or interrupted trial keeps that device and driver on WSI on subsequent automatic launches. Check the prior session log before retrying. A marker alone does not establish device loss.

On a busy Present after the first 2 ms, the worker uses its own high-resolution timer to request a 0.5 ms wait. Use `-Dephemera.vulkan.dxgiPreciseRetry=false` to restore the 2 ms park. The `present(...)` breakdown is only available for completed slow presents matching the sampled sequence. First-call and maximum call time include scheduling gaps. Both are included in total time.

For Vulkan DXGI experiments, `-Dephemera.vulkan.dxgiAdaptiveRetry=true` spaces retries on the same back buffer after at least eight retries and 64 µs of backpressure. It requests 8 µs between attempts until 256 µs, then 16 µs until the existing 2 ms timer threshold. The first flush, stop checks and 100 ms deadline still apply. With `-Dephemera.diag.vulkan=true`, each `VkDxgiDiag` interval reports the number of completed frames that needed a retry, the total completed frames and the total retry count. Counters are sampled independently across threads. Compare several intervals and check the total frame time, Vulkan wait and presentation time together.

Keep adaptive retries and `-Dephemera.vulkan.dxgiAsyncSubmit=true` opt-in. On the RX 9070 XT, spacing reduced rejected calls without a repeatable throughput gain. The combined experiment also weakened camera-pan 0.1% lows at 1440p and 1% lows at 1080×720. Recheck both resolutions separately before changing defaults.

#### Vulkan completion before the DXGI copy

The worker checks the frame's timeline once, polls for up to 150 µs on a miss, then waits in bounded Vulkan semaphore slices. To isolate the polling cost, set `-Dephemera.vulkan.dxgiWorkerSpinUs=0` and restart. The range is 0–150 µs. The initial check, copy ordering, timeout recovery and shutdown interlock apply at every setting. This is separate from the idle worker's parking policy.

With `-Dephemera.diag.vulkan=true`, each `VkDxgiDiag` interval splits successful timeline completions into initial checks (`ready`), later polls (`spin`) and semaphore waits (`wait`). `polls` counts extra counter queries. `spinUs`, `waitUs` and `busyUs` are **interval totals**. The last includes all presentation time on frames that needed retries. `gap4` counts busy frames exactly four sequences after the preceding busy frame. Average across several intervals because the counters are sampled independently. A blocking wait includes outstanding GPU work and worker wake-up time. Use `-Dephemera.diag.vkTimestamps=true` separately to examine GPU work.

On the RX 9070 XT, direct waits removed nearly 97 additional queries per frame in the 1440p diagnostic pan. The order-balanced runs with diagnostics off showed essentially unchanged 1440p throughput and worse 1080×720 frame pacing. Keep the 150 µs default. Never bypass the semaphore wait on an incomplete frame.

For multiplayer hitches, inspect the timing of Bobby snapshots, entity creation and registration, and the reason for a vanilla input poll separately from GPU waits. Keep live block entities on the client thread and preserve packet order, full cache contents and the vanilla input handoff.

On the experimental Vulkan path the worker requests `DXGI_PRESENT_DO_NOT_WAIT`. A busy response flushes the pending copy once and retries only presentation of that same back buffer. After 100 ms the presenter stands down for the session. This budget includes the first attempt. It cannot interrupt a native driver call already in progress. Keep the worker close interlock and bounded render-thread backstop.

On fallback, retain the surface's obligation to drain stale WSI acquires even if the failed DXGI core was already destroyed. Check the actual Vulkan timeline before attributing worker lag to a stalled GPU. A confirmed `VK_ERROR_DEVICE_LOST` stays terminal for that device across teardown. Inspect the worker phase, presented sequence, D3D fence and removal HRESULT alongside Vulkan progress. A timeout alone does not prove device loss.

### 3.1 Never issue unbounded `vkQueueWaitIdle()`
- **Pitfall:** Vanilla `VulkanQueue.waitIdle()` discards its `VkResult` and blocks indefinitely on a hung GPU or driver TDR. Treating a returned `waitIdle()` as proof of GPU idle can destroy in-flight Vulkan imports.
- **Guardrail:** Replace unbounded queue-idle waits with bounded, result-checked fence waits (`VulkanQueueWait.waitQueueBounded`). Skip queue-idle waits entirely after an earlier timeline/backpressure drain has already timed out.

### 3.2 Never reuse signaled binary semaphores after a failed drain
- **Pitfall:** Clearing the acquire-drain buffer *before* `vkCreateFence` and `vkQueueSubmit2` succeed loses the indices of still-signaled binary semaphores. Subsequent swapchain recreation can mark the pool idle and reuse a signaled semaphore, triggering Vulkan validation errors or hangs.
- **Guardrail:** Clear recorded semaphore indices *only* after the queue accepts the drain submission; keep timed-out fences tracked independently until `VK_SUCCESS`, and gate `AcquireSemaphorePool.idle()` on zero pending indices and zero pending fences.

### 3.3 Failed async submits must be terminal for downstream waits and presents
- **Pitfall:** Consuming `asyncError` on the render thread once can leave another lane or a later `awaitSubmitted()` call believing an empty queue means submit `N` succeeded, allowing `vkWaitSemaphores` or `vkQueuePresentKHR` against an unsignaled semaphore.
- **Guardrail:** Publish `lastSubmittedIndex` only *after* a successful submit, maintain a sticky `submitFailed` flag that rejects unpublished indices across submit, present, acquire, and `awaitSubmitted()`, and guard `VulkanQueue.Submission.close()` against duplicate submission during `VulkanCommandEncoder.destroy()`.

### 3.4 Barrier chaining to present semaphores
- **Pitfall:** Transitioning a swapchain image to `PRESENT_SRC_KHR` with `dstStageMask = NONE` while signaling the present semaphore on `BLIT` leaves the layout transition unordered before presentation.
- **Guardrail:** Match the `PRESENT_SRC_KHR` barrier's `dstStageMask` to the signal stage (`BLIT` / `TRANSFER`), and validate sync changes with Vulkan Synchronization Validation.

### 3.5 Off-thread DXGI worker Vulkan lifetime on shutdown
- **Pitfall:** When `Ephemera-DxgiPresent` waits on Vulkan timeline semaphores off-thread, a worker stalled in D3D11 `Present` for frame `N` while `N+1` is queued can time out teardown (`1.5 s` join), wake up after Minecraft destroys `submitSemaphore` / `VkDevice`, and crash inside `vkGetSemaphoreCounterValue` / `vkWaitSemaphores`. Checking `stopFlag` alone also leaves an already-entered native Vulkan call unprotected.
- **Guardrail:**
  1. Check `workerStop` at the top of `workerLoop()` before consuming any queued frame and again before `CopyResource`/`Present`.
  2. Bracket every worker Vulkan call in a lock-free 4-state access gate (`IDLE <-> IN_VK`, fenced to `CLOSED` or `CLOSING_IN_VK -> CLOSED` via `beginClose()` before `c.destroy()`).
  3. Retain any hook still executing a native Vulkan call in `LINGERING_VULKAN_HOOKS` and enforce `ensureWorkerVulkanStoppedForShutdown(TEARDOWN_WAIT_NS)` at `VulkanCommandEncoder.destroy()` HEAD (before `vkDestroySemaphore`) and before `vkDestroyDevice`.
  4. Free worker native scratch *only* when `workerExited == true`.

### 3.6 Deferred import retirement vs. fatal errors & transient recovery
- **Pitfall 1:** Gating retired-import polling on `isActive()` or `isEnabled()` prevents deferred cleanup after `permanentFallback`, leaking VRAM and leaving `gpuDrainTimedOut` stuck forever.
- **Pitfall 2:** Setting `gpuDrainTimedOut` for DXGI-only failures when Vulkan is already drained turns a recoverable fallback into a crash on the next swapchain reconfigure.
- **Pitfall 3:** Sampling `workerVkFatalError` *before* joining the worker can misclassify a late `VK_ERROR_DEVICE_LOST` as a transient timeout and re-arm DXGI after cooldown.
- **Pitfall 4:** Skipping hardware GPU timestamps for *capped/VSync* AMD Anti-Lag frames starves `vulkanEstimatedGpuBusyNs()`, collapsing submit pacing to a fixed 450 µs fallback.
- **Guardrail:** Poll `hasRetiredImports()` unconditionally in frame hooks; record a slot's timeline sync in `commitFrame` *before* tearing down a failed core; recheck `workerVkFatalError` *after* `c.destroy()` joins the worker; keep hardware timestamps active for capped/VSync frames; and map synchronous acquire `VK_TIMEOUT` to recoverable `VK_ERROR_OUT_OF_DATE_KHR`.

---

## 4. High-Polling-Rate Input (1–8 kHz Mice), Win32 Pumps, & Keyboard Layouts

### 4.1 `GetRawInputBuffer` does not clear `QS_RAWINPUT` (full-core spin)
- **Pitfall:** `GetRawInputBuffer` drains raw mouse packets without clearing the thread queue's `QS_RAWINPUT` wake flag. `WaitMessage()` then returns immediately ~1,000,000 times/s whenever the mouse moves, saturating a CPU core and hammering the `win32k` USER lock needed by the render thread's message pump.
- **Guardrail:** Clear `QS_RAWINPUT` with a filtered `PeekMessageW(..., WM_INPUT, WM_INPUT, PM_REMOVE | PM_NOYIELD)` and retain a bounded `GetRawInputData` safety valve if consecutive buffer reads return empty while `WM_INPUT` remains queued.

### 4.2 Clear pending registration flags on permanent failure
- **Pitfall:** If raw-input registration fails and marks the worker `unavailable=true` while leaving `desiredRegistered=true`, a pre-wait check that skips `WaitMessage()` while `desiredRegistered != registered` turns permanent fallback into an infinite full-core spin.
- **Guardrail:** Under `SYNC_LOCK`, clear `desiredRegistered`, advance `appliedGen`, refuse late activations once unavailable, and wait for `RIDEV_REMOVE` before restoring GLFW.

### 4.3 Unbounded `glfwPollEvents()` under 4–8 kHz mouse floods
- **Pitfall:** Each legacy `WM_MOUSEMOVE` message costs ~90 µs on Windows; during fast flicks and PvP duels at 4–8 kHz, GLFW's unbounded `PeekMessage` loop causes 8–74 ms render-thread hitches even while off-thread raw mouse owns camera movement.
- **26.2 OpenGL and Vulkan DXGI polling** uses Windows delivery order from the first eligible poll during uncapped, grabbed foreground gameplay with buffered raw input. Check live ownership at each poll. Grab and screen transitions still force vanilla GLFW. Check the 300 µs or 64-message budget between dispatches. A budget exit forces another poll at the next opportunity. No queued clicks or releases are discarded. A single slow OS call or callback can still exceed the budget. Check `pollDet`, `msgs` and `slowMsg` to distinguish retrieval time from dispatch time.
- **Guardrail:** Native GLFW uses vanilla polling by default. On GLFW Windows builds (`1.21.11`, `26.1.2`, `26.2`), `-Dephemera.win32.boundedPoll=true` selects the older filtered pump and `false` disables both ordered and filtered polling. Restrict both pumps to grabbed foreground gameplay with buffered raw mouse active. The filtered pump can itself cause periodic handoffs to vanilla, even without mouse reports.
  - **Never swallow `WM_QUIT`:** `PeekMessageW` *always* retrieves `WM_QUIT` regardless of min/max message filters, including during mouse-move cleanup. Always inspect the returned message ID and preserve/repost `WM_QUIT`.
  - **Preserve AltGr `GetMessageTime()`:** GLFW detects AltGr on international keyboard layouts by comparing `VK_CONTROL`'s message timestamp (`GetMessageTime()`) against the paired `VK_MENU` (Right Alt). Removing a stale `WM_MOUSEMOVE` *after* removing `VK_CONTROL` overwrites `GetMessageTime()` and leaves Left Ctrl stuck. Peek `RANGE_LOW` with `PM_NOREMOVE` and drain stale `WM_MOUSEMOVE`s *before* removing `VK_CONTROL`.
  - **Never gate `glfwPollEvents()` when buffered raw mouse is OFF:** Leaving a 250 µs poll gate armed when GLFW owns mouse motion starves camera aim across frames.
  - **Never invoke `MouseHandler.handleAccumulatedMovement()` twice in one frame:** It breaks 1:1 turn pairing and conflicts with mods hooking mouse movement.
  - **Never double-poll on tick frames from a stale frame-head clock:** If `beforeSingleTick` already refreshed OS events after a slow packet drain, advance `lastInputPollNs` so `beforeMouseMovement` does not immediately trigger a second redundant `glfwPollEvents()` after a sub-500 µs tick.
  - **Never reuse a button-before-`WM_INPUT` bounded pump in unbuffered GLFW raw mode:** When `windowsBufferedRawMouseInput` is `false`, GLFW receives camera motion from `WM_INPUT`; prioritizing `WM_LBUTTONDOWN` ahead of `WM_INPUT` reorders clicks ahead of aim. Remember also that disabling `windowsBufferedRawMouseInput` disables *both* `Win32BoundedPump` and `RawMouseResampler` on GLFW builds—log the effective resampling state explicitly.
  - **Stall-verified polling-rate warnings only:** Only warn players to lower polling rate after repeated `>= 3 ms` poll stalls coincide with confirmed `>= 2,500 Hz` polling, and display the toast only on safe menu screens—never mid-fight.

### 4.4 Never treat 1–2 count orthogonal mouse steps as direction reversals
- **Pitfall:** Checking strict `dot > 0` in `RawMouseResampler` treats orthogonal integer quantization steps during shallow diagonal tracking (`(+1,0) -> (0,+1) -> (+1,0)` at 1–8 kHz) as reversals, flushing the interpolation buffer hundreds to thousands of times per second and causing visible micro-jitter during slow strafing/tracking.
- **Guardrail:** Track a decayed recent turn direction (`dirX/Y`), permit small (`|x|+|y| <= 2`) orthogonal quantization steps (`dotLast >= 0 && dotDir >= 0`), and still flush immediately on any negative dot against either `last` or `dir` (catching reversals routed through a perpendicular report such as `(+1,0) -> (0,+1) -> (-1,0)`), on zero-sum opposite batches, and on deliberate large 90° snap flicks (`|x|+|y| > 2`). Keep `Win32RawMouseParser` batch-boundary and intra-batch direction checks aligned with the exact same predicate.

---

## 5. CPU Scheduling, Wait Primitives, & Chunk-Loading Equivalence

### 5.1 Windows `parkNanos` timer overshoot (~1.0–1.5 ms)
- **Pitfall:** Calling `LockSupport.parkNanos(250_000L)` on a normal 0.35 ms DXGI slot wait oversleeps 1.0–1.5 ms on Windows, cutting uncapped FPS in half and crushing 1% lows (`902 -> 355 FPS`).
- **Guardrail:** Spin with `Thread.onSpinWait()` for short waits up to ~2 ms (`PRE_INPUT_SPIN_NS = 2_000_000L`), and park in bounded slices only once a genuine multi-millisecond stall occurs.

### 5.2 Never starve worldgen/chunk workers to inflate FPS
- **Pitfall:** Reserving CPU cores away from `Worker-Main` or lowering background worker scheduling too aggressively raises benchmark FPS by silently dropping loaded chunks (`loadedChunksEnd` down 15–25% in `chunk_flight_load` / `worldgen_frontier`).
- **Guardrail:** Do not reserve CPU cores away from Minecraft's worker pools. Check chunk-count equivalence (`<= 5%` delta) in flight and worldgen workloads whenever changing thread scheduling or packet budgets.

### 5.3 Never downgrade present-worker priority below the render thread
- **Pitfall:** Creating `Ephemera-DxgiPresent` at `Thread.MAX_PRIORITY` (Windows base 10 / `THREAD_PRIORITY_HIGHEST`) and then calling `SetThreadPriority(hThread, THREAD_PRIORITY_ABOVE_NORMAL)` (base 9) without checking the current priority *demotes* the present worker below the render thread, ZGC, JIT, and sound threads—causing severe priority-inversion stalls (`10–19 ms`) whenever background CPU work competes for cores.
- **Guardrail:** Always read `GetThreadPriority` first (`raiseThreadPriorityAtLeast`) and never downgrade a thread already running at a higher native priority.

### 5.4 Throttle high-FPS OpenAL sound-listener updates
- **Pitfall:** Checking only bit-exact equality in `SoundListenerMixin` still dispatches a `SoundEngine` OpenAL listener update on every frame while turning the camera—waking the sound thread and locking OpenAL `2,500–4,000 times/second`.
- **Guardrail:** Rate-limit small continuous orientation/position updates to ~250 Hz (`4 ms`), while bypassing the throttle immediately on teleports (`>= 1` block), snap turns (`> ~32°`), or `loadLibrary`/`stopAll`/`destroy`.

### 5.5 Verify micro-optimizations empirically
- **Pitfall 1:** User-mode spinning (`600 µs`) on Vulkan timeline counters before `vkWaitSemaphores` hurt 1% lows in both `camera_pan` and `combat`.
- **Pitfall 2:** Profiler stacks showing 4–6% in a `@WrapMethod` bridge frame are *inclusive* of the wrapped method; check self time before rewriting clean hooks.

---

## 6. Multiplayer Packets, World Saves, & Mod Compatibility

### 6.1 `BundlePacket` atomicity and single-use modded `Iterable`s
- **Pitfall:** Vanilla executes every sub-packet in a `BundlePacket` atomically and stores the caller's `Iterable` reference directly. Splitting bundles breaks game invariants; iterating an unfamiliar `Iterable` (e.g., a mod's single-use `stream::iterator`) during budget classification consumes and drops the bundle's packets before vanilla handles them.
- **Guardrail:** Classify only the outer `BundlePacket` in `PacketBudgetClassifier`: inspect `subPackets()` *only* when `subPackets instanceof Collection<?>`, short-circuit `col.size() >= 64` in O(1), count every element against the cap even if `size()` lies, and conservatively classify non-`Collection` iterables, `null`s, malformed entries, and nested bundles as `PKT_HEAVY` without consuming them.
- **Also classify chunk-cache shifts:** Treat `ClientboundSetChunkCacheCenterPacket` and `ClientboundSetChunkCacheRadiusPacket` as heavy while keeping `ClientboundChunkBatchFinishedPacket` exempt so server chunk-batch timing is never artificially inflated.
- **Bound tick packet budgets cumulatively between packets:** Do not let backlog-age scaling plus a gameplay tail add up to 10–16+ ms across multiple packets (`6 ms` escalated slice + `4 ms` tail = `10 ms`). Enforce a single cumulative `hardDeadlineNs` (`startNs + 6 ms`) across both the slice and gameplay tail (with `TICK_GAMEPLAY_TAIL_EXTRA_NS = 2 ms` so base `4 ms + 2 ms = 6 ms`, and escalated `5–6 ms` slices shrink their tail to stay within `6 ms`). Note that individual packets still execute atomically once started, and exempt packets or 120 ms anti-starvation drains are intentionally unbounded — log the slowest individual `>= 2 ms` packet class in `FrameStallDiagnostics` so single-packet spikes can be targeted directly.

On 26.2 the vanilla chunk center update writes two coordinates. Bobby 5.2.15 also saves outgoing chunks and loads replacements. Its ascending dirty-section loop has two overlapping planes per step. Only this verified version can skip the repeats. Preserve first-touch order and every save, light update and replacement callback. The slowest bundle's `bobby(save=… load=…)` times are inclusive and must not be added to packet time.

### 6.2 All-or-nothing gates for chunk-save & shared-state optimizations
- **Pitfall 1:** Clearing a chunk's unsaved flag (`ChunkResaveMixin`) when any companion mutation-tracking mixin failed to apply can silently lose player world edits. Gate on *every* companion mixin applying cleanly, and fail safe.
- **Pitfall 2:** Reusing mutable matrices or color objects across deferred/batched draws (`SkyRendererBatchMixin`) silently corrupts earlier draws unless copied immediately on submission.

---

## 7. Packaging, No-Fabric-API, Access Wideners, & Multi-Version Porting

### 7.1 Zero Fabric API bytecode dependencies & safe resource lookups
- **Pitfall 1:** Any direct `net/fabricmc/fabric/*` bytecode reference crashes Fabric-Loader-only setups. Keep integrations optional via reflection.
- **Pitfall 2:** Without Fabric API, mod assets like `ephemera:video_settings` post-chains may not mount. Calling vanilla `getPostChain(...)` on an unmounted asset does **not** just return `null`—it invokes `Minecraft.triggerResourcePackRecovery()`, which either wipes all of the player's enabled resource packs or triggers `emergencySaveAndCrash`.
- **Guardrail:** Check resource availability before calling `getPostChain(...)`, scan every shipped jar for `0` `net/fabricmc/fabric/` bytecode refs, and run a live no-Fabric-API smoke test (including opening Ephemera's settings screen).

### 7.2 Transitive access wideners
- **Pitfall:** Loom dev workspaces with Fabric API on the classpath can hide private/package-private Minecraft accesses that throw `IllegalAccessError` when launched without Fabric API.
- **Guardrail:** Audit every production jar's bytecode against unmodified Minecraft plus Ephemera's own `.accesswidener` (must report `0` issues).

### 7.3 Shared-source portability across all 6 versions
- **No GLFW imports in shared `src/client/java`:** MC `26.3`, `26.4`, and `26.4.1` ship SDL3 with no `lwjgl-glfw`. Route native window handles and input polling through `RenderPlatform`.
- **LWJGL 3.3.3 compatibility for `1.21.11`:** Check `JNI.invoke*` and `User32.*` overloads against LWJGL 3.3.3 (not only 3.4.1).
- **Strict `.patch` alignment:** `versions/opengl/patches/` and `versions/26.4/patches/` apply at exact line numbers (`java-diff-utils`). Moving or inserting lines in patched files (`SettingsTab.java`, `VulkanCommandEncoderMixin.java`, `RenderPlatform.java`) breaks builds until patches are regenerated.
- **Use `-Pephemera.minecraft=<ver>`:** That is the Gradle property that selects a target version (into `build/minecraft-<ver>/`). Verify all 6 versions (`26.2`, `26.3`, `26.4`, `26.4.1`, `26.1.2`, `1.21.11`) compile and pass tests after shared or 26.2 edits.

---

## 8. Benchmarking, Forensics, & External Confounders

### 8.1 Check companion mods, overlays, and Windows background services first during live jitter forensics
- **Pitfall:** External client visual effects and Windows background services frequently mimic engine/presentation stutter:
  - **Aurora directional motion blur (`motionBlurDirectional=true`):** Divides single-frame yaw delta by `60 * dt`; at 3,000–4,000 FPS with 1,000–2,000 Hz mice, alternating zero-delta and full-delta frames create continuous camera blur flicker even with flat frame pacing.
  - **Background CPU loads (Gradle builds, compilers, agents, high-priority RGB daemons like SignalRGB):** Compete with the AMD/NVIDIA user-mode D3D11/Vulkan driver threads (which run at normal priority 8), triggering 10–19 ms presentation stalls.
  - **Radeon Software Performance Overlay / PresentMon capture & Windows Game DVR (`BcastDVRUserService` timeouts):** Can trigger 8–12 ms periodic `glfwPollEvents()` / `submit` / DWM stalls even on an otherwise quiet system.
- **Guardrail:** Always inspect active companion mod configs (e.g., `aurora.json`, `ephemera.json`) and background system activity, disable extra HUD/visual overlays during controlled benchmarks, and A/B suspect external settings before rewriting presentation pipelines.

### 8.2 PresentMon capture pitfalls at 3,000–6,000 FPS
- **Pitfall:** At multi-thousand FPS, PresentMon's ETW buffer drops ~70% of frames in periodic ~750 ms blind gaps, writing bogus `700+ ms` `FrameTime` rows immediately after each gap. CSV timestamps can also have timezone offsets that produce `captureStatus: no-overlap` in automated summaries.
- **Guardrail:** Analyze only gap-free steady segments of PresentMon CSVs, cross-check against in-game probe JSONs and JFR wall-time/CPU-cycle counters, and never cite unverified summary fields.

### 8.3 Keep benchmark baselines strictly comparable
- Never compare G1 runs against ZGC runs (G1 pauses depress 1% lows).
- Never mix JFR-instrumented runs with `--no-jfr` benchmark numbers.
- Follow the 10-workload uninstrumented ZGC protocol in [AGENTS.md](../AGENTS.md) and pair it with `camera_pan`, high-poll `combat`, focus/resize stress harnesses, and live multiplayer sessions.

---

## 9. Pre-Ship Checklist for Performance Changes

1. **Unit & regression tests:** 100% pass with 0 failures/errors across `:core:test`, `:api:test`, and all 6 Minecraft versions (`-Pephemera.minecraft=<ver> test`).
2. **Packaging & compatibility:** ZIP integrity clean, `0` `net/fabricmc/fabric/` bytecode refs, `0` transitive access-widener issues against unmodified Minecraft, strict patches clean across all 6 versions.
3. **Runtime safety:** Live Vulkan + OpenGL focus/resize/VSync/cap stress (`failures=0`, `focusDroppedDxgi=0`), live no-Fabric-API smoke (`0` failed mixins, settings screen opens cleanly), and live smoke launch per shipped version.
4. **Performance honesty:** Report `Avg FPS`, `1% Low`, `0.1% Low`, `p99`, `max`, `> 1 ms` / `> 2 ms` outliers, allocation rate, and `loadedChunksEnd`—including any trade-offs or caveats.
5. **Dual-advisor review:** Independently audit concurrency, Vulkan/Win32 lifetimes, bytecode, and test artifacts before shipping.
