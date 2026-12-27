# Ephemera Agent Guidelines

## Default Performance Benchmark Presentation

Whenever presenting performance benchmarks, multi-config comparisons, or before/after FPS gains in this repository, use the standardized interactive HTML benchmark report format as the default presentation.

### 1. Standard Benchmark Protocol
- Disable Aurora Client's extra HUD items for benchmarks. Keep the vanilla HUD and scripted inventory workload. Leave Aurora hitboxes off when OneClient runs without them. Apply these settings only to benchmark copies and report the overlay state.
- Run uninstrumented (`--no-jfr`) on a quiet CPU/GPU using the 10-workload suite:
  - **RD 20 (`--suite all --render-distance 20 --duration 30 --no-jfr`)**: `terrain_vista_rd20`, `dense_world_crowd`, `chunk_rebuild_burst`, `gui_pvp_hud`, `mouse_whip_flick`, `block_fluid_storm`, `chunk_flight_load`, `worldgen_frontier`.
  - **RD 32 (`--suite default --render-distance 32 --duration 30 --no-jfr`)**: `terrain_vista_rd32` and `chunk_rebuild_burst_rd32` (mapped from `chunk_rebuild_burst` at RD 32).
- Runs use ZGC with Minecraft's launcher defaults (`--gc zgc`, the default). Reports made before this option used G1, whose pauses lower 1% lows: do not compare them with ZGC runs. Rerun the older build, or pass `--gc g1`. State the collector in the report subtitle.
- Sample each workload for 30 seconds (uncapped, uninstrumented); summarize each configuration with **10-scene geometric means** for `Avg FPS`, `1% Low FPS`, `p99 (ms)`, and `Alloc (MB/s)`.
- Report deltas with correct directionality: **higher is better** for `Avg FPS` and `1% Low FPS`; **lower is better** for `p99 (ms)` and `Alloc (MB/s)`.

### 2. Shareable Standalone HTML Report Format
Generate a self-contained single `.html` file (zero external CDN or network dependencies; save outside tracked git files unless asked to commit) with this exact structure:
- **Themes & Actions**:
  - Default dark theme (`data-theme="dark"`) with a `Light Mode` / `Dark Mode` toggle button and an `Export CSV` button.
  - Dark palette: `--bg: #0c0e14`, `--surface: #131722`, `--surface-2: #1a2030`, `--border: #252d40`, `--fg: #eef2f9`, `--muted: #8e99b3`, `--success: #34d399`, `--warning: #fbbf24`, series colors `--c1: #3b82f6`, `--c2: #2dd4bf`, `--c3: #f59e0b`, `--c4: #a78bfa`, `--c5: #f472b6`.
  - Light palette: `--bg: #f4f6fb`, `--surface: #ffffff`, `--surface-2: #e9eef7`, `--border: #d5dce9`, `--fg: #111827`, `--muted: #5b667a`, `--success: #059669`, `--warning: #d97706`, series colors `--c1: #2563eb`, `--c2: #0d9488`, `--c3: #d97706`, `--c4: #7c3aed`, `--c5: #db2777`.
- **Layout (`max-width: 1020px`)**:
  1. **Header**: Title + concise metadata subtitle (`MC version(s) · GPU · CPU · resolution · mod versions · No JFR`) on the left; `Export CSV` and `Light Mode` buttons right-aligned on the top row.
  2. **Controls bar**: Interactive tab groups for **MC Version** (when multiple versions are tested, e.g. `MC 26.3 | MC 26.2`), **Backend** (`Vulkan | OpenGL`), and **Metric** (`Avg FPS | 1% Low FPS | p99 (ms) | Alloc (MB/s)`).
  3. **KPI Cards**: One card per configuration (`border-top: 3px solid var(--c*)`) showing the 10-scene geomean, `% vs Baseline` (typically Sodium), and optional `vs previous report` delta when comparing against an earlier release.
  4. **Key FPS Gains Strip**: 3 compact highlight cards (e.g. `Ephemera vs Baseline`, `Ephemera + Aurora vs Baseline + Aurora`, and either `Upgrade Gains vs Previous Report` or `Aurora Retention %`).
  5. **Grouped Horizontal Bar Chart**: Color legend + one row per workload (`grid-template-columns: 185px minmax(0, 1fr) 70px`), showing workload title + short description, stacked color-coded bars with compact monospace values (bold on primary Ephemera series), and a right-aligned `% vs Baseline` delta column.
  6. **Full Data Table**: All workloads + highlighted `Geomean (10 workloads)` footer row, using concise column headers (`padding: 8px 8px`) so all columns (including `Eph vs Sod` and `Eph+A vs Sod+A`) fit within `1020px` without horizontal clipping.
  7. **CSV Export**: Downloads all included versions, backends, workloads, and configs with columns `mc_version,backend,workload,config,avg_fps,low_1pct_fps,p99_ms,median_ms,alloc_mb_s`.

### 3. Inline Chat Rendering (T3 Code)
When presenting benchmarks in chat where inline HTML rendering (`html_preview` / `html_render`) is available:
- Render a companion **theme-native inline version** of the interactive chart (version/backend/metric switchers + KPI cards + 10-workload grouped horizontal bars) using T3 CSS variables (`--card`, `--secondary`, `--foreground`, `--muted-foreground`, `--border`, `--success`, `--warning`, `--chart-1`..`--chart-5`, `--radius`, `--font-sans`, `--font-mono`), with no page background or outer card, and visually verify via `html_preview` before calling `html_render`.
- Also provide a clickable link to the full standalone shareable `.html` file (which includes the dark/light toggle, full data table, and CSV export).

## Describing changes for users

Every pull request description and every set of release notes opens with a `## What's new` section. The Discord update feed (`.github/workflows/discord-release.yml`) posts it word for word, so write it for Ephemera players, most of whom are not programmers:

- 1-5 short bullets in plain English: what changed for them and why it matters, e.g. "Resource packs can now be reordered by dragging."
- Name features as they appear to users. No file, class or function names, commit hashes, PR numbers, checksums, CI or build details.
- Fold internal work into one bullet ("Behind-the-scenes fixes and cleanup."). If nothing changes for users, write only `No user-facing changes.` and the PR is not announced.
- Technical detail, verification and rationale go in the sections after it.

A change pushed without a PR carries the same bullets in its commit message, under a plain `What's new:` line (Git drops lines that start with `#`). Releases without their own section are announced from the PR and commit sections since the previous release.

## Performance, Smoothness, & Gameplay-Quality Guardrails

**Zero-regression rule:** Under no circumstances may an FPS optimization regress frame-pacing smoothness, 1%/0.1% lows, camera/aim feel, input correctness, server/protocol safety, or mod compatibility. Before designing, modifying, or reviewing any FPS, pacing, presentation, input, entity/combat, packet-budgeting, or cross-version change, read both the mandatory guardrails below and the full technical breakdown in [docs/performance-pitfalls.md](docs/performance-pitfalls.md).

### Mandatory Pitfall Warnings (Do Not Regress)
1. **Smoothness beats headline FPS — measure the full distribution:** Never trade flat frame times, 1%/0.1% lows, camera step p99, or `mouseSampleToCompletion` for higher Avg FPS. Evaluate interleaved, order-balanced quiet-PC A/B runs across **both** GPU/present-bound (`1440p`) and CPU-bound (`720p`) workloads, checking `Avg FPS`, `1% Low`, `0.1% Low`, `p99`, `max`, frames `>1 ms`/`>2 ms`, `Alloc (MB/s)`, and chunk-loading equivalence (`loadedChunksEnd` within `<= 5%`).
2. **Presentation & DXGI Flip-Model safety:**
   - Latch transient DXGI state (`frameStartedTransient`) at `onFrameHead` *before* sleep/poll so alt-tab, unpause, and server-transfer frames never drop DXGI mid-frame into a 0.5–1.8 s WSI stall, while still honoring live blockers (VSync, user FPS cap, minimize, capture, native Reflex) and preventing fresh DXGI entry while paused/capped.
   - **Never** call `PeekMessage` / pump Win32 messages inside mid-frame backpressure or worker-join waits (re-enters GLFW `WM_SIZE` mid-frame and destroys active GL textures / drops resize flags).
   - Key OpenGL DXGI FBO caches on `GlTexture` object identity (never reusable `int` GL IDs) and keep Vulkan (`maxQ=2/maxLat=2/sigInt=1`) and OpenGL (`maxQ=5/maxLat=6/sigInt=2`) DXGI queues tuned independently.
   - Always hide the DXGI child HWND and disarm deferred show before any native WSI/WGL swap.
   - Do not shorten `PRE_INPUT_SLOT_WAIT_MAX_NS` below `25 ms` (splits stalls across input and makes aim stale), do not re-introduce synchronous render-thread GPU pacing (`dxgiPaceGpu=vk|d3d` lost `40–46%` FPS), and do not enable ungated pre-input catch-up spin by default (regresses 720p Avg FPS by `3.7–6.4%`).
3. **Vulkan synchronization & shutdown lifetimes:**
   - **Never** issue unbounded `vkQueueWaitIdle()`; use bounded, result-checked fence waits and skip queue-idle waits after a prior drain timeout.
   - **Never** clear recorded WSI acquire-drain semaphore indices before `vkCreateFence` and `vkQueueSubmit2` succeed; track timed-out fences independently and gate `AcquireSemaphorePool.idle()` on zero pending indices and zero pending fences.
   - Failed async submits must remain terminal for unpublished indices across submit, present, acquire, and `awaitSubmitted()`; guard `VulkanQueue.Submission.close()` against duplicate submission.
   - Bracket all off-thread DXGI worker Vulkan calls in the 4-state `WorkerTimelineHook` close interlock before `vkDestroySemaphore`/`vkDestroyDevice`, reap `hasRetiredImports()` unconditionally even after `permanentFallback`, recheck `workerVkFatalError` *after* worker join, and keep hardware GPU timestamps active on capped/VSync AMD Anti-Lag frames.
4. **High-polling-rate input (1–8 kHz mice) & Win32 pumps:**
   - Always clear `QS_RAWINPUT` with a filtered `WM_INPUT` `PeekMessageW` (+ bounded `GetRawInputData` safety valve) and clear `desiredRegistered` under `SYNC_LOCK` on permanent raw-mouse registration failure—otherwise the reader thread spins a full core and stalls `glfwPollEvents()`.
   - In `Win32BoundedPump`: never swallow `WM_QUIT` (`PeekMessageW` always retrieves `WM_QUIT` regardless of filters); drain stale `WM_MOUSEMOVE` *before* removing `VK_CONTROL` so AltGr `GetMessageTime()` stays intact; never arm a poll gate or reorder clicks ahead of `WM_INPUT` when buffered raw mouse is OFF; never invoke `handleAccumulatedMovement()` twice in one frame; and only show high-polling-rate warnings on safe menu screens after stall-verified high-Hz polls.
   - In `RawMouseResampler` & `Win32RawMouseParser`: permit small (`|x|+|y| <= 2`) orthogonal quantization steps and expired minor-axis wobble without false flushes, while keeping seeded per-report batch replay (`<= TAIL_SIZE`) strictly equivalent to split reports and still flushing genuine reversals immediately.
5. **CPU scheduling, wait primitives, & audio:**
   - **Never** call Windows `LockSupport.parkNanos` on short `< 2 ms` waits (1.0–1.5 ms OS timer overshoot halves FPS and crushes 1% lows).
   - **Never** reserve CPU cores away from `Worker-Main` or starve chunk/worldgen threads to inflate FPS.
   - **Never** downgrade `Ephemera-DxgiPresent` below its existing Windows priority (causes 10–19 ms priority-inversion stalls under CPU contention).
   - Keep OpenAL sound-listener updates throttled (~250 Hz) with instant bypass on teleports, snap turns, and lifecycle calls.
6. **Multiplayer packets, world saves, & mod/multi-version compatibility:**
   - Keep `BundlePacket` execution atomic and never iterate unknown/single-use `Iterable`s during classification (inspect only `Collection<?>`, O(1) short-circuit `>= 64`, classify non-collections as heavy).
   - Keep cumulative tick packet budgets bounded between packets (`<= 6 ms`), and keep chunk-resave skipping gated on *every* companion mutation-tracking mixin applying cleanly.
   - Maintain **zero** `net/fabricmc/fabric/` bytecode references and **zero** transitive access-widener issues across all 6 shipped jars (`26.2`, `26.3`, `26.4`, `26.4.1`, `26.1.2`, `1.21.11`); verify resource availability before calling vanilla `getPostChain(...)` (otherwise missing assets trigger resource-pack wipe or crash without Fabric API).
   - Keep `src/client/java` free of GLFW imports (26.3+ uses SDL3), preserve LWJGL 3.3.3 compatibility (`1.21.11`), and keep strict `.patch` files aligned across versions.
7. **Forensics & profiling honesty:**
   - Check companion mod configs (`aurora.json` directional motion blur, overlays, recording) and background CPU loads before blaming the engine.
   - Never cite mid-session JFR attach's first `ObjectAllocationSample` per thread as steady-state allocation (it carries the thread's entire lifetime allocation weight); never mix G1 vs ZGC or JFR vs `--no-jfr`; and exclude PresentMon post-gap blind-window rows.
