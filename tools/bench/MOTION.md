# Checking camera motion on a high-refresh display

Use the motion suite separately from the ten throughput workloads. It turns the
camera at 36 degrees per second using Minecraft's interpolation clock and samples
the yaw that the renderer produced. The benchmark does not move the physical mouse.

On Windows, make the test monitor the default display and leave the game focused.
The runner uses its usual benchmark world and creates a fresh game directory under
`build/bench`. It replaces the previous benchmark game directory for the same
target and backend. Keep any saves you care about outside it.

```powershell
python tools/bench/run_bench.py --targets ephemera --minecraft 26.2 --backends VULKAN --suite motion --render-distance 20 --duration 30 --no-jfr --borderless --refresh-hz 240 --fps-cap 240 --vsync --presentmon auto --out build/bench/pan-capped
python tools/bench/run_bench.py --targets ephemera --minecraft 26.2 --backends VULKAN --suite motion --render-distance 20 --duration 30 --no-jfr --borderless --refresh-hz 240 --presentmon auto --out build/bench/pan-unlimited
```

Set `--refresh-hz` to the display's actual rate. This supplies a reference for
analysis and does not change the display mode. The motion suite keeps the game's
normal presentation policy. Verify the selected Vulkan mode in the game log.

- Check that `unfocusedFrames` is zero before using a run to judge foreground
  motion. This counts render starts where Minecraft reported an inactive window.
  Older runs without this field have unknown focus status.
- In the benchmark JSON, check for repeated and reversed camera steps. At 240 FPS
  a steady pan should advance about 0.15 degrees per frame. Unlimited uses the mean
  step as its reference, so compare those errors only at similar frame rates.
- `lateMotion` counts render-end intervals over 115% of the period at
  `lateMotionReferenceHz`, using the FPS cap or the display refresh rate
  when unlimited. The GC counter can change during concurrent collection.
  A tick or collection in the interval does not establish the cause of a delay.
  `withBoth` counts the overlap. The 32 longest intervals include the ending
  render duration, completion interval after pacing, and interpolation and
  camera steps on that frame and the next. Compare `interpolationMs` and
  `nextInterpolationMs` to see how much movement followed a stall. The script applies each turn when
  Minecraft consumes input and samples yaw at the end of rendering. Check that
  `scriptedTurns` and `pairedTurns` both equal `cameraSteps + 1`, then check
  `maxYawErrorDegrees` for any mismatch between requested and rendered yaw.
  Older captures without these fields applied the turn one frame later.
  Missing or empty late-motion data means the frame streams could not be
  aligned or no reference was available. A measured run with no late frames reports zero.
- For aligned events, `previousRenderEndToCompletionMs`, `completionToInputMs`,
  `inputToRenderMs`, and `renderMs` add up to the render-end interval.
  Replace the first part with `renderEndToCompletionMs` to get the completion
  interval instead. These fields are omitted if either sum fails to match the
  recorded interval. This helps separate time finishing the previous frame
  from a slow tick or a wait for a Vulkan image in the current frame.
- For a delay after rendering, check `previousFrameTail` first. The previous
  frame's submission and presentation are part of the current render-end
  interval. The current frame's corresponding work appears in `frameTail`
  and affects its completion interval. Each breakdown sums to its own
  render-end-to-completion time. `beforeSubmitMs` includes the benchmark
  callback, surface blit and Ephemera's optional pre-submit wait. `submitMs`
  and `presentMs` bracket the calls on the CPU, including any other hooks
  between the markers. `submitToPresentMs` includes Ephemera's pre-present
  wait when active. `afterPresentMs` includes frame cleanup and any
  remaining limiter wait. These durations do not measure physical scanout.
  Missing, duplicate or out-of-order markers omit just that frame's breakdown.
- When all phase markers are present, `acquireMs` measures the call to
  obtain the next surface texture. `inputAfterAcquire` tells you whether the
  wait is part of `completionToInputMs` or `inputToRenderMs`. Do not add
  those overlapping totals together. For a separate breakdown of the time
  before rendering, sum `completionToPollMs`, `pollToTickHeadMs`,
  `tickHeadToGameClockMs`, `gameClockToSoundEndMs`, `soundEndToAcquireMs`,
  `acquireMs` and `acquireEndToRenderMs`. The first interval can include
  pre-input latency control. The game clock to sound interval includes
  queued work and simulation. A missing or repeated marker omits this breakdown.
- For long `inputToRenderMs` intervals, the six entries in `inputPreparation`
  sum to that interval. `mouseMs` includes the scripted turn and mouse handler.
  `mouseToExtractMs` covers updates and picking, plus surface acquisition when
  input comes first. `extractToLevelMs`, `levelMs` and `levelToExtractEndMs`
  split extraction into camera setup, world extraction and remaining work
  including the HUD. `extractEndToRenderMs` includes pending render tasks.
  These are elapsed times on the client thread, so a pause or preemption can
  inflate any one of them. Missing or inconsistent markers omit this group.
- To investigate a stall, omit `--no-jfr` on a separate motion run. Inspect
  execution and native samples, parks, monitor waits, sleeps, and file I/O
  on the render thread. The duration events have a 1 ms threshold. A gap
  between samples alone cannot tell you which function caused a stall.
- Check `gcBeans` before interpreting `gcCount`, `gcTimeMs` or `withGc`.
  The probe separates known concurrent cycles into `concurrentGcBeans`,
  `concurrentGcCount` and `concurrentGcTimeMs`. A cycle can span many frames
  while rendering continues. Older runs without these fields summed all beans.
  ZGC pause counters have millisecond precision, so a zero duration can include
  short pauses. For a diagnostic run, add
  `--extra-jvm="-Xlog:gc,safepoint:file=gc-pause.log:timemillis,level,tags"`.
  Compare the logged safepoint totals and timestamps in the benchmark game
  directory with the scene's `startEpochMs` plus each event's `endMs`. JVM
  timestamps already use epoch time. Apply any PresentMon offset only to its CSV.
- A frame in `noGcFrameMaxMs` had no observed change in the selected collection
  counters. It can still overlap a G1 remark pause. For each scene, use
  `noGcFrameMaxEndEpochMs` and subtract `noGcFrameMaxMs` to locate that interval
  in the GC log or the recording's `jdk.GCPhasePause` events. Allow about a
  millisecond for clock alignment.
- The default and full suites record inventory opening separately from steady
  `gui_pvp_hud` frames. Both timings start just before constructing the screen.
  `inventorySetupMs` ends when the screen has been set. `inventoryFirstRenderMs`
  includes setup and runs through the first render call, before presentation.
- When PresentMon coverage passes, `lateMotionContext` uses CPU start times
  within each late interval plus one target period on each side. It counts
  adjacent mode changes on a known common swapchain and reports the longest
  available display interval nearby. These windows can overlap. They do not
  identify the exact image displayed or establish why a frame was late.
- `interpolation` checks the 20 TPS clock used to draw moving entities. It adds
  whole client ticks to the partial tick read at render start, then compares each
  step with the interval between the corresponding frame completions. Compare
  `tickP99ErrorMs` with `normalP99ErrorMs` to spot uneven steps when simulation
  runs. An empty object means the sample counts did not line up. Frame completion
  is measured inside Minecraft and does not include monitor scanout.
- `mouseSampleInterval` measures time between calls that consume movement. Check
  whether frames containing a game tick deviate from the others. The in-game
  Diagnostics HUD instead measures changes in the delay between consuming input
  and the game's frame timing point.
- `mouseSampleToRender` measures the time from the mouse handler to the start
  of rendering. It includes any intervening wait for a Vulkan image. It excludes
  device polling time, GPU work and monitor scanout.
- `mouseSampleToCompletion` measures from the same handler until Minecraft
  finishes the frame, including any pre-present wait. Compare the tick and
  ordinary medians with `mouseSampleInterval`. A longer interval between reads
  can still deliver equally fresh input. `p99ChangeMs` measures the absolute
  change in sample age between consecutive frames. The first frame provides
  the starting point. Missing or duplicate reads invalidate this measurement.
  Frame completion does not measure physical display time.
- `simulatedRefresh` samples completed frames at eight possible refresh phases.
  It cannot observe monitor scanout, variable refresh, tearing or driver queues.
- In the presentation JSON, require `captureStatus` of `ok`. Check animation error,
  display latency and intervals longer than 1.5 target periods. Intervals crossing
  the scene boundary are excluded when the trace provides display latency.
  A frame that starts during the scene but reaches the display after it ends
  still counts toward trace coverage. Its latency and animation error are excluded.
  Multiple presents can affect a single refresh when tearing is allowed.
- A `trace-gap` status means that consecutive PresentMon v2 CPU timestamps on
  the same swapchain leave more than 2 ms unexplained after accounting for
  `FrameTime`. Inspect `captureGaps` for the scene-relative start and duration
  in milliseconds. The tool withholds display statistics for that scene and
  the combined run. A long frame fully covered by the trace remains measurable.
- The probe requests disabled command feedback and admin command logging in
  the benchmark world copy. This keeps scripted teleports and block edits from
  generating repeated chat messages and log writes. Use the same probe for all
  configurations when comparing runs. Check `commandFeedbackRequested` in
  the benchmark JSON and verify that the player reached the expected location.
- `displayHolds` lists up to 32 of the longest PresentMon v2 intervals over
  1.5 periods of the cap or, when unlimited, the specified refresh rate. Times
  are relative to scene start. `nextPresent` appears only if the next row on
  the same swapchain ends that interval within 0.01 ms. Use `gpuBusyMs` for
  active work and `gpuWaitMs` for idle time within `gpuTimeMs`. A long wait
  alone cannot identify the cause. Missing measurements remain null.
  For matched endpoints, `cpuStartGapMs` plus `displayLatencyChangeMs`
  accounts for the visible interval. `estimatedPresentGapMs` compares the
  two CPU start times plus each frame's CPU busy duration when available.
  A normal gap here with a long visible interval points to a delay after
  presentation began. The estimate does not measure physical scanout.
  `cpuWaitMs` records the reported wait until the next frame. Only explicit
  Present API measurements contribute to `presentApiMs`.
- `steadyPresentPairs` checks for short and long display intervals even when
  both estimated present gaps are within 2.5% of the target period.
  `checked` counts adjacent pairs with three verified display timestamps
  on one swapchain. `uneven` counts pairs at least 10% short and 10% long,
  in either order. `unevenWithModeChange` counts the subset with a known
  presentation mode change. Pairs can overlap. A mode change alone does
  not establish what caused the variation or what the panel displayed.
- For capped runs, `longDisplayContext` checks PresentMon v2 images held longer
  than 1.5 target periods. `checked` requires five increasing CPU start times
  on one swapchain, beginning one frame before the image. `steadyCpuStarts`
  counts windows with all four gaps within 15% of the target period.
  `nextDisplayUnknown` counts cases where the next CPU frame lacks display
  status. `steadyWithUnknown` counts the overlap. An unknown frame is not
  proof of a drop. CPU starts measure neither GPU completion nor scanout.
- With `--refresh-hz`, `simulatedDisplayAge` samples PresentMon v2 display events
  at eight fixed-refresh phases. Frame age runs from CPUStartDateTime to the
  sample. `ageChangeMs` measures absolute changes between consecutive samples
  in each phase. The signed change combines variation in DisplayLatency
  (`latencyChangeMs`) and time already visible at sampling (`holdChangeMs`).
  Their absolute percentiles do not add. A mode switch anywhere between the
  two events counts, even if the endpoint modes match. Discontinuous traces
  and mixed swapchains are excluded. This models timing at a fixed point on
  the display. It cannot measure mouse latency, physical scanout or tearing.
- Compare `sameModeAdjacentDeltaMs` and `modeSwitchAdjacentDeltaMs` with the full
  `adjacentDisplayDeltaMs`. The split uses three consecutive visible events on
  one swapchain. Both intervals must have known endpoint modes. The first or
  last pair can lack an endpoint and remain only in the full metric. A spike
  limited to mode switches warrants checking the driver scan cadence before
  changing frame pacing. PresentMon timestamps alone cannot establish which
  image was visible at a given scan line.
- If a borderless pan looks uneven at steady FPS, search Video Settings for
  `judder` and try turning off **Borderless Flip Optimization** on Windows.
  Repeat the same pan with the same cap and VSync setting. Check the display
  intervals, mode changes and display latency together. A steadier cadence can
  come at the cost of higher latency. For the benchmark's fresh profile, add
  `--no-borderless-flip` to the capped command and use a separate output
  directory such as `--out build/bench/pan-capped-flip-off`.
- If the clocks disagree, verify the offset against the game log and the trace
  before using `--clock-offset-ms`. Reprocess an existing capture with
  `present_trace.py --bench <json> --presentmon-csv <csv> --clock-offset-ms <offset>`.
  Discard incomplete captures even if the frame rate looks plausible.

## Continuous flight and combat

Run these separately from the ten throughput workloads. Each uses a fresh copy
of the benchmark world and keeps the game's presentation policy. The scripted
actions require an integrated server.

```powershell
python tools/bench/run_bench.py --targets ephemera --minecraft 26.3 --backends VULKAN --suite flight --duration 30 --no-jfr --borderless --fps-cap 240 --refresh-hz 240 --poll-hz 125 --require-display-timing --out build/bench/flight-125
python tools/bench/run_bench.py --targets ephemera --minecraft 26.2 --backends VULKAN --suite combat --duration 30 --no-jfr --borderless --fps-cap 240 --refresh-hz 240 --poll-hz 8000 --require-display-timing --out build/bench/combat-8000
```

- Use the actual display mode for `--refresh-hz`. A frame cap alone does not change
  that mode. `--require-display-timing` enables PresentMon and fails on missing,
  unfocused or incomplete captures. The runner keeps the raw data and records
  the reasons under `validationErrors`. Exclude these runs from display comparisons.
- `--poll-hz` accepts 125, 250, 500, 1000, 2000, 4000 or 8000. The probe adds
  integer relative counts to Minecraft's mouse accumulator before it consumes
  input. Counts follow a fixed timeline with fine tracking, reversals and rapid
  flicks. The probe exercises sensitivity and camera extraction. It bypasses USB,
  the OS queue and native event processing. Leave the physical mouse still.
- Flight sets eastward velocity to 4.8 blocks per tick. Check displacement against
  the number of game ticks. The warmup holds the spawn position, then the client
  advances using normal movement and collisions during measurement.
- Combat uses sprinting, lateral movement, the normal attack action, moving mobs,
  hit particles and block lighting updates. Check `targetHurtTicks` and
  `maxHurtDisplacementBlocks` for damage and movement after attacks. Movement can
  include the mob's own AI. `targetPositionPackets` counts relative movement updates
  for the attacked entity. `targetRepeatedPositions` counts repeated 3D
  render positions during movement on consecutive visible frames. These
  integrated-server updates omit real network delay, packet loss and remote players.
- The runner rejects stress scenes without captured mouse input, camera motion,
  player movement or matched mouse-to-completion samples. Combat also requires
  observed damage, server movement packets and moving target samples. Use
  `cameraDistanceDegrees` and `cameraDirectionChanges` for these paths. Steady-pan error has no useful meaning during an intentional flick.
  `mouseSampleToCompletion` ends at the game frame boundary. It excludes device
  polling latency and the remaining path to the display.
