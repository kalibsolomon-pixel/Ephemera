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

- In the benchmark JSON, check for repeated and reversed camera steps. At 240 FPS
  a steady pan should advance about 0.15 degrees per frame. Unlimited uses the mean
  step as its reference, so compare those errors only at similar frame rates.
- For capped runs, `lateMotion` counts render-end intervals over 115% of the
  target period. The GC counter can change during concurrent collection.
  A tick or collection in the interval does not establish the cause of a delay.
  `withBoth` counts the overlap. The 32 longest intervals include the ending
  render duration, completion interval after pacing, interpolation step, and
  camera steps on that frame and the next. The script applies each turn when
  Minecraft consumes input and samples yaw at the end of rendering. Check that
  `scriptedTurns` and `pairedTurns` both equal `cameraSteps + 1`, then check
  `maxYawErrorDegrees` for any mismatch between requested and rendered yaw.
  Older captures without these fields applied the turn one frame later.
  Missing or empty late-motion data means the frame streams could not be
  aligned or there was no cap. A measured run with no late frames reports zero.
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
- `simulatedRefresh` samples completed frames at eight possible refresh phases.
  It cannot observe monitor scanout, variable refresh, tearing or driver queues.
- In the presentation JSON, require `captureStatus` of `ok`. Check animation error,
  display latency and intervals longer than 1.5 target periods. Intervals crossing
  the scene boundary are excluded when the trace provides display latency.
  Multiple presents can affect a single refresh when tearing is allowed.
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
