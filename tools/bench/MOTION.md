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
- Compare `sameModeAdjacentDeltaMs` and `modeSwitchAdjacentDeltaMs` with the full
  `adjacentDisplayDeltaMs`. The split uses three consecutive visible events on
  one swapchain. Both intervals must have known endpoint modes. The first or
  last pair can lack an endpoint and remain only in the full metric. A spike
  limited to mode switches warrants checking the driver scan cadence before
  changing frame pacing. PresentMon timestamps alone cannot establish which
  image was visible at a given scan line.
- If the clocks disagree, verify the offset against the game log and the trace
  before using `--clock-offset-ms`. Reprocess an existing capture with
  `present_trace.py --bench <json> --presentmon-csv <csv> --clock-offset-ms <offset>`.
  Discard incomplete captures even if the frame rate looks plausible.
