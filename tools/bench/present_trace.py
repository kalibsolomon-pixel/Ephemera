"""Presentation-level frame pacing analyzer & PresentMon correlator for Ephemera benchmarks.

Captures or parses PresentMon CSV traces (v1 and v2 schemas), extracts displayed-frame intervals,
dropped frames, present modes (Hardware: Independent Flip vs Composed: Flip), GPU render duration,
and Present API waits, then correlates them with BenchProbe scene timestamps and Ephemera VkDiag
logs (acquire, blit, queue submit, semaphore wait, present).

CLI usage:
  python tools/bench/present_trace.py --bench bench-ephemera-vulkan.json --presentmon-csv trace.csv --log latest.log
"""
from __future__ import annotations

import argparse
import csv
import ctypes
import datetime as dt
import json
import math
import re
import shutil
import sys
from itertools import pairwise
from pathlib import Path
from typing import Any


PRESENTMON_SEARCH_PATHS = [
    Path(r"C:\Program Files\AMD\CNext\CNext\PresentMon-x64.exe"),
    Path(r"C:\Program Files\Intel\PresentMon\PresentMon.exe"),
    Path(r"C:\Program Files\Intel\PresentMon\PresentMon-x64.exe"),
    Path(r"C:\Program Files (x86)\Intel\PresentMon\PresentMon.exe"),
]

VK_DIAG_RE = re.compile(
    r"VkDiag\s+\[([^\]]+)\]:\s+"
    r"fps=([0-9.]+)\s+frame=([0-9.]+)us\s+\|\s+"
    r"render=([0-9.]+)us\s+acq=([0-9.]+)us\s+blit=([0-9.]+)us\s+"
    r"qsub=([0-9.]+)us\s+waitSem=([0-9.]+)us\s+pres=([0-9.]+)us\s+\|\s+"
    r"worker\[sub=([0-9.]+)us\s+pres=([0-9.]+)us\s+acq=([0-9.]+)us\]"
)


def find_presentmon(hint: str = "auto") -> Path | None:
    """Finds a usable PresentMon executable, or returns None when unavailable."""
    if not hint:
        return None
    if hint.lower() != "auto":
        p = Path(hint)
        return p if p.is_file() else None
    for name in ("PresentMon-x64.exe", "PresentMon.exe", "PresentMon"):
        found = shutil.which(name)
        if found:
            return Path(found)
    for candidate in PRESENTMON_SEARCH_PATHS:
        if candidate.is_file():
            return candidate
    return None


def build_presentmon_command(exe: Path, pid: int, output_csv: Path) -> list[str]:
    """Builds a scoped PresentMon command targeting a single game PID."""
    return [
        str(exe),
        "--session_name",
        f"EphemeraBench_{pid}",
        "--process_id",
        str(pid),
        "--output_file",
        str(output_csv),
        "--no_console_stats",
        "--date_time",
    ]


# EVENT_TRACE_PROPERTIES up to the two offsets consists of a 48-byte WNODE_HEADER,
# 14 DWORDs and one HANDLE. Windows writes the two trailing names into this buffer.
class _TraceProperties(ctypes.Structure):
    _fields_ = [
        ("size", ctypes.c_uint32), ("rest_of_wnode", ctypes.c_byte * 44),
        ("settings", ctypes.c_uint32 * 14), ("logger_thread", ctypes.c_void_p),
        ("file_offset", ctypes.c_uint32), ("name_offset", ctypes.c_uint32),
        ("name", ctypes.c_wchar * 1024), ("file", ctypes.c_wchar * 1024),
    ]


def flush_presentmon(pid: int) -> int:
    """Deliver only this benchmark's ETW buffers before high FPS overruns PresentMon's queue."""
    props = _TraceProperties(size=ctypes.sizeof(_TraceProperties),
                             name_offset=_TraceProperties.name.offset, file_offset=_TraceProperties.file.offset)
    control = ctypes.windll.advapi32.ControlTraceW
    control.argtypes = (ctypes.c_uint64, ctypes.c_wchar_p, ctypes.POINTER(_TraceProperties), ctypes.c_uint32)
    control.restype = ctypes.c_uint32
    return control(0, f"EphemeraBench_{pid}", ctypes.byref(props), 3)  # EVENT_TRACE_CONTROL_FLUSH


def _parse_float(value: str | None) -> float | None:
    if value is None:
        return None
    s = value.strip()
    if not s or s.upper() == "NA":
        return None
    try:
        v = float(s)
        return v if math.isfinite(v) else None
    except ValueError:
        return None


def _parse_epoch_ms(raw: str | None) -> float | None:
    """Parses PresentMon --date_time ISO-like timestamps into local epoch milliseconds."""
    if not raw:
        return None
    s = raw.strip()
    if not s:
        return None
    # PresentMon outputs e.g. "2026-11-23 13:45:12.123456789" or ISO 8601
    s = s.replace(" ", "T")
    # AMD's PresentMon emits an unpadded local hour, e.g. 2026-12-13 0:19:13.834206200.
    if len(s) > 12 and s[10] == "T" and s[11].isdigit() and s[12] == ":":
        s = s[:11] + "0" + s[11:]
    if "." in s:
        head, frac = s.split(".", 1)
        # Strip trailing timezone if present, clamp subseconds to microseconds
        tz = ""
        for sep in ("Z", "+", "-"):
            idx = frac.find(sep)
            if idx >= 0:
                tz = frac[idx:]
                frac = frac[:idx]
                break
        frac = (frac[:6]).ljust(6, "0")
        s = f"{head}.{frac}{tz}"
    try:
        parsed = dt.datetime.fromisoformat(s.replace("Z", "+00:00"))
        return parsed.timestamp() * 1000.0
    except ValueError:
        return None


def _percentile(sorted_vals: list[float], p: float) -> float:
    if not sorted_vals:
        return 0.0
    idx = min(len(sorted_vals) - 1, max(0, math.ceil(p * len(sorted_vals)) - 1))
    return sorted_vals[idx]


def _tail_fps(sorted_ms: list[float], frac: float) -> float:
    if not sorted_ms:
        return 0.0
    n = len(sorted_ms)
    k = max(1, math.ceil(n * frac))
    tail_sum = sum(sorted_ms[n - k :])
    return (k * 1000.0) / tail_sum if tail_sum > 0.0 else 0.0


def _summarize_ms(values: list[float]) -> dict[str, float]:
    if not values:
        return {
            "samples": 0,
            "avgMs": 0.0,
            "medianMs": 0.0,
            "p95Ms": 0.0,
            "p99Ms": 0.0,
            "maxMs": 0.0,
            "avgFps": 0.0,
            "onePercentLowFps": 0.0,
            "pointOnePercentLowFps": 0.0,
        }
    s = sorted(values)
    total = sum(s)
    n = len(s)
    avg_ms = total / n
    return {
        "samples": n,
        "avgMs": round(avg_ms, 3),
        "medianMs": round(_percentile(s, 0.50), 3),
        "p95Ms": round(_percentile(s, 0.95), 3),
        "p99Ms": round(_percentile(s, 0.99), 3),
        "maxMs": round(s[-1], 3),
        "avgFps": round(1000.0 / avg_ms, 2) if avg_ms > 0.0 else 0.0,
        "onePercentLowFps": round(_tail_fps(s, 0.01), 2),
        "pointOnePercentLowFps": round(_tail_fps(s, 0.001), 2),
    }


def parse_presentmon_csv(csv_path: Path) -> list[dict[str, Any]]:
    """Parses a PresentMon v1 or v2 CSV file into normalized per-present records."""
    rows: list[dict[str, Any]] = []
    if not csv_path.is_file():
        return rows
    with csv_path.open("r", encoding="utf-8-sig", errors="ignore", newline="") as f:
        reader = csv.DictReader(f)
        if not reader.fieldnames:
            return rows
        fields = {name.strip(): name for name in reader.fieldnames}

        def get(row: dict[str, str], *candidates: str) -> str | None:
            for c in candidates:
                key = fields.get(c)
                if key is not None:
                    val = row.get(key)
                    if val is not None and val.strip() != "":
                        return val
            return None

        for raw in reader:
            ms_between_presents = _parse_float(get(raw, "MsBetweenPresents", "FrameTime"))
            ms_between_display = _parse_float(get(raw, "MsBetweenDisplayChange", "MsBetweenDisplayChanges", "DisplayedTime"))
            ms_in_present_api = _parse_float(get(raw, "MsInPresentAPI", "PresentAPITime"))
            # Time until completion, total GPU duration, and active work have different origins.
            ms_render_complete = _parse_float(get(raw, "MsUntilRenderComplete"))
            ms_until_displayed = _parse_float(get(raw, "MsUntilDisplayed", "DisplayLatency"))
            # Batching describes how a present was submitted, not whether it was shown.
            dropped_raw = get(raw, "Dropped")
            if dropped_raw and dropped_raw.strip().upper() == "NA":
                dropped_raw = None
            if dropped_raw is not None:
                dropped: bool | None = dropped_raw.strip().lower() in ("1", "true", "yes")
            elif ms_between_display is not None:
                dropped = ms_between_display <= 0.0
            else:
                # Non-elevated or windowed Composed: Flip traces emit NA for DisplayedTime/DisplayLatency.
                dropped = None
            present_mode = (get(raw, "PresentMode") or "Unknown").strip()
            time_sec = _parse_float(get(raw, "TimeInSeconds", "CPUStartTime"))
            epoch_ms = _parse_epoch_ms(get(raw, "CPUStartDateTime", "DateTime", "CPUStartTime"))
            rows.append(
                {
                    "timeSec": time_sec,
                    "swapchain": get(raw, "SwapChainAddress"),
                    "epochMs": epoch_ms,
                    "cpuFrameTimeMs": _parse_float(get(raw, "FrameTime")) if "CPUStartDateTime" in fields else None,
                    "msBetweenPresents": ms_between_presents,
                    "msBetweenDisplayChange": ms_between_display,
                    "forwardDisplayInterval": get(raw, "DisplayedTime") is not None,
                    "msInPresentApi": ms_in_present_api,
                    "cpuBusyMs": _parse_float(get(raw, "CPUBusy", "MsCPUBusy")),
                    "cpuWaitMs": _parse_float(get(raw, "CPUWait", "MsCPUWait")),
                    "msUntilRenderComplete": ms_render_complete,
                    "gpuTimeMs": _parse_float(get(raw, "GPUTime", "MsGPUTime", "GPUDuration")),
                    "gpuBusyMs": _parse_float(get(raw, "GPUBusy", "MsGPUBusy", "MsGPUActive")),
                    "gpuWaitMs": _parse_float(get(raw, "GPUWait", "MsGPUWait")),
                    "msUntilDisplayed": ms_until_displayed,
                    "animationErrorMs": _parse_float(get(raw, "AnimationError", "MsAnimationError")),
                    "tearingAllowed": (get(raw, "AllowsTearing") or "").strip().lower() in ("1", "true", "yes"),
                    "dropped": dropped,
                    "presentMode": present_mode,
                }
            )
    return rows


def _absolute_ms(samples: list[float]) -> dict[str, float | int | None]:
    values = sorted(abs(v) for v in samples)
    return {
        "samples": len(values),
        "median": round(_percentile(values, 0.5), 3) if values else None,
        "p95": round(_percentile(values, 0.95), 3) if values else None,
        "p99": round(_percentile(values, 0.99), 3) if values else None,
    }


def _visible_pair(a: dict, b: dict) -> bool:
    """Confirm two adjacent v2 display events share a measured interval."""
    if not a.get("swapchain") or a["swapchain"] != b.get("swapchain") or b.get("sceneStart"):
        return False
    for row in (a, b):
        latency = row.get("msUntilDisplayed")
        if (not row.get("forwardDisplayInterval") or row["dropped"] is not False
                or row.get("epochMs") is None or latency is None or latency < 0):
            return False
    gap = b["epochMs"] - a["epochMs"]
    duration = a["msBetweenDisplayChange"]
    return (gap > 0 and duration is not None and duration > 0
            and abs(gap + b["msUntilDisplayed"] - a["msUntilDisplayed"] - duration) <= 0.01)


def _estimated_present_gap(a: dict, b: dict) -> float | None:
    # CPU busy ends at the present call. CPUWait can include work outside that call.
    gap = b["epochMs"] - a["epochMs"]
    first, second = a.get("cpuBusyMs"), b.get("cpuBusyMs")
    if (first is not None and second is not None and 0 <= first <= min(gap, a["msUntilDisplayed"]) + 0.01
            and 0 <= second <= b["msUntilDisplayed"] + 0.01 and gap + second > first):
        return gap + second - first
    return None


def _steady_present_pairs(rows: list[dict], period: float) -> dict[str, int]:
    """Count alternating visible steps despite steady present starts."""
    checked = uneven = switched = 0
    previous = None
    for a, b in pairwise(rows):
        gap = _estimated_present_gap(a, b) if _visible_pair(a, b) else None
        if gap is None or abs(gap - period) > 0.025 * period:
            previous = None
            continue
        if previous is not None:
            checked += 1
            short, long = sorted((previous["msBetweenDisplayChange"], a["msBetweenDisplayChange"]))
            if short <= period * 0.9 and long >= period * 1.1:
                uneven += 1
                modes = {previous["presentMode"], a["presentMode"], b["presentMode"]}
                switched += len(modes) > 1 and "Unknown" not in modes
        previous = a
    return {"checked": checked, "uneven": uneven, "unevenWithModeChange": switched}


def summarize_present_rows(rows: list[dict[str, Any]], target_fps: int = 0, *,
                           valid_capture: bool = True) -> dict[str, Any]:
    """Computes displayed-frame pacing, drop rate, latency, and PresentMode distribution."""
    total = len(rows)
    presents = [r["msBetweenPresents"] for r in rows if r["msBetweenPresents"] is not None and r["msBetweenPresents"] > 0.0]
    tracked = rows if valid_capture else []
    display_tracking_available = any(r["dropped"] is not None for r in tracked)
    displays = []
    deltas = []
    same_mode_deltas = []
    switch_deltas = []
    mode_changes = 0
    previous = earlier = None
    for r in tracked:
        duration = r["msBetweenDisplayChange"]
        if r["dropped"] is not False or duration is None or duration <= 0:
            previous = earlier = None
            continue
        displays.append(duration)
        # A long-short pair can average exactly one refresh per frame. Only compare
        # consecutive visible intervals from the same scene and swapchain.
        if (previous is not None and not r.get("sceneStart")
                and previous.get("swapchain") == r.get("swapchain")):
            deltas.append(duration - previous["msBetweenDisplayChange"])
            if "Unknown" not in (previous["presentMode"], r["presentMode"]):
                mode_changes += int(previous["presentMode"] != r["presentMode"])
            # Two intervals span three visible events. DisplayedTime describes the
            # interval starting at an event, MsBetweenDisplayChange the one ending there.
            if earlier is not None:
                modes = (earlier["presentMode"], previous["presentMode"], r["presentMode"])
                forward = r.get("forwardDisplayInterval", False)
                if ("Unknown" not in modes and forward == earlier.get("forwardDisplayInterval", False)
                        and forward == previous.get("forwardDisplayInterval", False)):
                    group = same_mode_deltas if modes[0] == modes[1] == modes[2] else switch_deltas
                    group.append(deltas[-2] if forward else deltas[-1])
            earlier = previous
        else:
            earlier = None
        previous = r
    present_api = [r["msInPresentApi"] for r in rows if r["msInPresentApi"] is not None and r["msInPresentApi"] >= 0.0]
    gpu_complete = [
        r["msUntilRenderComplete"]
        for r in rows
        if r["msUntilRenderComplete"] is not None and r["msUntilRenderComplete"] >= 0.0
    ]
    displayed_lat = [
        r["msUntilDisplayed"]
        for r in tracked
        if r["dropped"] is False and r["msUntilDisplayed"] is not None and r["msUntilDisplayed"] >= 0.0
    ]
    dropped = sum(1 for r in tracked if r["dropped"] is True)
    displayed = sum(1 for r in tracked if r["dropped"] is False)
    errors = [r["animationErrorMs"] for r in tracked
              if r["dropped"] is False and r.get("animationErrorMs") is not None]
    modes: dict[str, int] = {}
    for r in rows:
        m = r["presentMode"]
        modes[m] = modes.get(m, 0) + 1

    out: dict[str, Any] = {
        "presentCount": total,
        "displayTrackingAvailable": display_tracking_available,
        "displayedCount": displayed,
        "unknownCount": total - displayed - dropped,
        "droppedCount": dropped,
        "droppedPct": round(dropped * 100.0 / (displayed + dropped), 2) if display_tracking_available else None,
        "tearingAllowedCount": sum(1 for r in rows if r.get("tearingAllowed")),
        "absoluteAnimationErrorMs": _absolute_ms(errors),
        "adjacentDisplayDeltaMs": _absolute_ms(deltas),
        "sameModeAdjacentDeltaMs": _absolute_ms(same_mode_deltas),
        "modeSwitchAdjacentDeltaMs": _absolute_ms(switch_deltas),
        "presentModeChangeCount": mode_changes,
        "presentInterval": _summarize_ms(presents),
        "displayInterval": _summarize_ms(displays),
        "presentApiMs": _absolute_ms(present_api),
        "gpuRenderCompleteMs": _absolute_ms(gpu_complete),
        **{key: _absolute_ms([r[key] for r in rows if r.get(key) is not None and r[key] >= 0])
           for key in ("cpuBusyMs", "cpuWaitMs", "gpuTimeMs", "gpuBusyMs", "gpuWaitMs")},
        "displayLatencyMs": {
            "median": round(_percentile(sorted(displayed_lat), 0.50), 3) if displayed_lat else 0.0,
            "p99": round(_percentile(sorted(displayed_lat), 0.99), 3) if displayed_lat else 0.0,
        },
        "presentModes": modes,
    }
    if target_fps > 0 and displays:
        out["steadyPresentPairs"] = _steady_present_pairs(tracked, 1000.0 / target_fps)
        late_ms = (1000.0 / target_fps) * 1.15
        late_disp = sum(1 for d in displays if d > late_ms)
        out["targetFps"] = target_fps
        out["lateDisplayedCount"] = late_disp
        out["lateDisplayedPct"] = round((late_disp * 100.0) / len(displays), 2)
        out["longDisplayCount"] = sum(d > 1500.0 / target_fps for d in displays)
    return out


def parse_vkdiag_log(log_path: Path | None) -> dict[str, Any]:
    """Parses Ephemera VkDiag telemetry lines from a Minecraft latest.log file."""
    if log_path is None or not log_path.is_file():
        return {"samples": 0}
    samples: list[dict[str, float]] = []
    mode = ""
    for line in log_path.read_text(encoding="utf-8", errors="ignore").splitlines():
        m = VK_DIAG_RE.search(line)
        if not m:
            continue
        mode = m.group(1)
        samples.append(
            {
                "fps": float(m.group(2)),
                "frameUs": float(m.group(3)),
                "renderUs": float(m.group(4)),
                "acquireUs": float(m.group(5)),
                "blitUs": float(m.group(6)),
                "queueSubmitUs": float(m.group(7)),
                "waitSemUs": float(m.group(8)),
                "presentUs": float(m.group(9)),
                "workerSubmitUs": float(m.group(10)),
                "workerPresentUs": float(m.group(11)),
                "workerAcquireUs": float(m.group(12)),
            }
        )
    if not samples:
        return {"samples": 0}

    def avg(key: str) -> float:
        return round(sum(s[key] for s in samples) / len(samples), 1)

    return {
        "samples": len(samples),
        "mode": mode,
        "avgFps": avg("fps"),
        "avgFrameUs": avg("frameUs"),
        "avgRenderUs": avg("renderUs"),
        "avgAcquireUs": avg("acquireUs"),
        "avgBlitUs": avg("blitUs"),
        "avgQueueSubmitUs": avg("queueSubmitUs"),
        "avgWaitSemUs": avg("waitSemUs"),
        "avgPresentUs": avg("presentUs"),
        "avgWorkerSubmitUs": avg("workerSubmitUs"),
        "avgWorkerPresentUs": avg("workerPresentUs"),
        "avgWorkerAcquireUs": avg("workerAcquireUs"),
    }


def _display_holds(rows: list[dict], period_ms: float, start_ms: float) -> list[dict]:
    """Show the following present only if it actually ends the measured v2 hold."""
    events = []
    for i, a in enumerate(rows):
        duration = a["msBetweenDisplayChange"]
        if (a["dropped"] is not False or not a["forwardDisplayInterval"]
                or not duration or duration <= 1.5 * period_ms or a["msUntilDisplayed"] is None
                or a["epochMs"] is None or a["msUntilDisplayed"] < 0):
            continue
        begin = a["epochMs"] + a["msUntilDisplayed"]
        event = {"startMs": round(begin - start_ms, 3), "durationMs": duration, "mode": a["presentMode"]}
        b = rows[i + 1] if i + 1 < len(rows) else None
        if b and _visible_pair(a, b):
            event["nextPresent"] = {k: b.get(k) for k in ("gpuTimeMs", "gpuBusyMs", "gpuWaitMs", "presentMode")}
            gap = b["epochMs"] - a["epochMs"]
            event["cpuStartGapMs"] = round(gap, 4)
            event["displayLatencyChangeMs"] = round(b["msUntilDisplayed"] - a["msUntilDisplayed"], 4)
            present_gap = _estimated_present_gap(a, b)
            if present_gap is not None:
                event["estimatedPresentGapMs"] = round(present_gap, 4)
        events.append(event)
    return sorted(events, key=lambda e: e["durationMs"], reverse=True)[:32]


def _long_display_context(rows: list[dict], period_ms: float) -> dict[str, int]:
    """Look for long v2 display intervals even when the CPU frame clock stays steady."""
    checked = steady = unknown = both = 0
    for i, row in enumerate(rows):
        if (row["dropped"] is not False or not row["forwardDisplayInterval"]
                or (row["msBetweenDisplayChange"] or 0) <= 1.5 * period_ms
                or not row["swapchain"] or i < 1 or i + 3 >= len(rows)):
            continue
        # One CPU interval before the image, two during a typical missed refresh,
        # and one after. Keep NA display rows in the timeline for their CPU starts.
        window = rows[i - 1:i + 4]
        if any(r["swapchain"] != row["swapchain"] or r["epochMs"] is None for r in window):
            continue
        gaps = [b["epochMs"] - a["epochMs"] for a, b in zip(window, window[1:])]
        if min(gaps) <= 0 or any(r.get("sceneStart") for r in window[1:]):
            continue
        regular = all(abs(gap - period_ms) <= 0.15 * period_ms for gap in gaps)
        missing = rows[i + 1]["dropped"] is None
        checked += 1
        steady += regular
        unknown += missing
        both += regular and missing
    return {"checked": checked, "steadyCpuStarts": steady, "nextDisplayUnknown": unknown,
            "steadyWithUnknown": both}


def _late_motion_context(events: list[dict], rows: list[dict], start_ms: float, period_ms: float) -> list[dict]:
    """CPU-start timestamps give a neighbourhood, not an exact mapping to scanout."""
    context = []
    for event in events:
        end = event["endMs"]
        begin = end - event["intervalMs"]
        nearby = [r for r in rows if begin - period_ms <= r["epochMs"] - start_ms <= end + period_ms]
        changes = 0
        for a, b in zip(nearby, nearby[1:]):
            if (a["swapchain"] and a["swapchain"] == b["swapchain"]
                    and "Unknown" not in (a["presentMode"], b["presentMode"])
                    and a["presentMode"] != b["presentMode"]):
                changes += 1
        durations = [r["msBetweenDisplayChange"] for r in nearby
                     if r["dropped"] is False and r["msBetweenDisplayChange"]]
        context.append({**event, "nearbyPresents": len(nearby), "modeChanges": changes,
                        "maxDisplayIntervalMs": max(durations, default=None)})
    return context


def _refresh_frame_age(rows: list[dict[str, Any]], hz: int) -> dict[str, Any]:
    """Sample PresentMon v2 CPU frame age at eight fixed-refresh phases, independent of game FPS."""
    if not 1 <= hz <= 2000:
        return {}
    visible = [r for r in rows if r["dropped"] is False and r["msBetweenDisplayChange"] is not None]
    if not visible or not visible[0]["swapchain"] or any(r["dropped"] is None for r in rows):
        return {}
    modes_known = all(r["presentMode"] != "Unknown" for r in visible)
    events = []
    switches = 0
    end = 0.0
    for position, r in enumerate(visible):
        latency = r["msUntilDisplayed"]
        duration = r["msBetweenDisplayChange"]
        if (not r["forwardDisplayInterval"] or r["swapchain"] != visible[0]["swapchain"]
                or latency is None or latency < 0 or duration <= 0 or r["epochMs"] is None):
            return {}
        cpu = r["epochMs"] - visible[0]["epochMs"]
        start = cpu + latency
        if not math.isfinite(start + duration):
            return {}
        if events:
            # CPUStartDateTime + DisplayLatency should agree with the preceding
            # DisplayedTime endpoint. Reject gaps instead of inventing held frames.
            if abs(start - end) > 0.01 or cpu < events[-1][1]:
                return {}
            switches += int(r["presentMode"] != visible[position - 1]["presentMode"])
        events.append((start, cpu, switches))
        end = start + duration

    period = 1000.0 / hz
    intervals = math.floor((end - events[0][0]) / period) - 1
    if not 1 <= intervals <= 1_000_000:
        return {}
    ages, changes, steady, switched = [], [], [], []
    latency_changes, hold_changes = [], []
    repeats = 0
    for phase in range(8):
        index = 0
        for i in range(intervals + 1):
            sample = events[0][0] + (i + (phase + 0.5) / 8) * period
            prior = index
            while index + 1 < len(events) and events[index + 1][0] <= sample:
                index += 1
            ages.append(sample - events[index][1])
            if i:
                repeats += int(prior == index)
                delta = ages[-1] - ages[-2]
                changes.append(delta)
                latency_delta = visible[index]["msUntilDisplayed"] - visible[prior]["msUntilDisplayed"]
                latency_changes.append(latency_delta)
                hold_changes.append(delta - latency_delta)
                if modes_known:
                    (steady if events[prior][2] == events[index][2] else switched).append(delta)
    return {"hz": hz, "phases": 8, "repeatedFrames": repeats, "frameAgeMs": _absolute_ms(ages),
            "ageChangeMs": _absolute_ms(changes), "latencyChangeMs": _absolute_ms(latency_changes),
            "holdChangeMs": _absolute_ms(hold_changes), "sameModeAgeChangeMs": _absolute_ms(steady),
            "modeSwitchAgeChangeMs": _absolute_ms(switched)}


def _capture_gaps(rows: list[dict], scene_origin_ms: float) -> list[dict]:
    """Find holes in the v2 CPU timeline independently of displayed-frame count."""
    gaps = []
    for a, b in pairwise(rows):
        duration = a["cpuFrameTimeMs"]
        if duration is None or duration <= 0 or not a["swapchain"] or a["swapchain"] != b["swapchain"]:
            continue
        # FrameTime includes a real CPU stall. Only flag time absent from the trace.
        # Allow for millisecond timestamp rounding and clock jitter.
        end = a["epochMs"] + duration
        missing = b["epochMs"] - end
        if missing > 2.0:
            gaps.append({"startMs": round(end - scene_origin_ms, 3), "durationMs": round(missing, 3)})
    return gaps


def correlate_run(
    bench_json: Path,
    presentmon_csv: Path | None,
    log_path: Path | None = None,
    out_json: Path | None = None,
    clock_offset_ms: int = 0,
) -> dict[str, Any]:
    """Correlates BenchProbe JSON scenes with PresentMon displayed-frame rows and VkDiag logs."""
    bench = json.loads(bench_json.read_text(encoding="utf-8"))
    fps_cap = int(bench.get("fpsCap", 0) or 0)
    refresh_hz = int(bench.get("refreshHz", 0) or 0)
    target_fps = fps_cap or refresh_hz
    rows = parse_presentmon_csv(presentmon_csv) if presentmon_csv else []
    has_epoch = any(r["epochMs"] is not None for r in rows)

    correlated_scenes: dict[str, Any] = {}
    measured_rows = []
    for scene_name, sc in bench.get("scenes", {}).items():
        start_ms = sc.get("startEpochMs")
        end_ms = sc.get("endEpochMs")
        if has_epoch and start_ms is not None and end_ms is not None:
            window = [r for r in rows if r["epochMs"] is not None and start_ms <= r["epochMs"] + clock_offset_ms < end_ms]
            # PresentMon v2 measures how long this image stayed visible. The last frame can
            # include teardown. V1 instead measures time since the preceding display change.
            # Keep the present for coverage checks but omit intervals crossing either edge.
            for i, row in enumerate(window):
                duration = row["msBetweenDisplayChange"]
                latency = row["msUntilDisplayed"]
                if latency is None:
                    continue
                displayed_at = row["epochMs"] + clock_offset_ms + latency
                # A CPU frame can start during the scene but reach the display
                # during teardown. Keep its presentation status for coverage.
                if displayed_at >= end_ms:
                    window[i] = {**row, "msUntilDisplayed": None, "msBetweenDisplayChange": None,
                                 "animationErrorMs": None}
                    continue
                if duration is None or duration <= 0:
                    continue
                begin = displayed_at if row["forwardDisplayInterval"] else displayed_at - duration
                if begin < start_ms or begin + duration > end_ms:
                    window[i] = {**row, "msBetweenDisplayChange": None}
        else:
            window = []
        if window:
            window[0] = {**window[0], "sceneStart": True}
        measured_rows.extend(window)
        expected = sc.get("samples", 0)
        # BenchProbe times deltas, so it normally sees one fewer sample than presents.
        # Permit a few boundary frames, but never turn gaps in ETW into "visible stutters".
        status = "ok"
        gaps = _capture_gaps(window, start_ms - clock_offset_ms) if window else []
        if not window:
            status = "no-overlap" if rows else "no-trace"
        elif expected and abs(len(window) - expected) > max(4, expected * 0.01):
            status = "frame-count-mismatch"
        elif gaps:
            status = "trace-gap"
        elif not any(r["dropped"] is False and r["msBetweenDisplayChange"] for r in window):
            status = "no-display-timing"
        correlated_scenes[scene_name] = {
            "captureStatus": status,
            "unfocusedFrames": sc.get("unfocusedFrames"),
            "expectedFrames": expected,
            "bench": {
                "avgFps": sc.get("avgFps", 0.0),
                "medianMs": sc.get("medianMs", 0.0),
                "p99Ms": sc.get("p99Ms", 0.0),
                "maxMs": sc.get("maxMs", 0.0),
                "onePercentLowFps": sc.get("onePercentLowFps", 0.0),
                "renderMedianMs": sc.get("renderMedianMs", 0.0),
                "renderP99Ms": sc.get("renderP99Ms", 0.0),
                "lateFramePct": sc.get("lateFramePct", 0.0),
            },
            "presentation": summarize_present_rows(window, target_fps, valid_capture=status not in ("frame-count-mismatch", "trace-gap")),
        }
        if gaps:
            correlated_scenes[scene_name]["captureGaps"] = gaps
        if status == "ok" and refresh_hz:
            model = _refresh_frame_age(window, refresh_hz)
            if model:
                correlated_scenes[scene_name]["simulatedDisplayAge"] = model
        events = sc.get("lateMotion", {}).get("events", [])
        if status == "ok" and target_fps > 0 and correlated_scenes[scene_name]["presentation"].get("longDisplayCount"):
            scene = correlated_scenes[scene_name]
            scene["displayHolds"] = _display_holds(window, 1000 / target_fps, start_ms - clock_offset_ms)
            if fps_cap > 0:
                scene["longDisplayContext"] = _long_display_context(window, 1000 / fps_cap)
        reference = sc.get("lateMotionReferenceHz", fps_cap)
        if status == "ok" and events and reference > 0:
            correlated_scenes[scene_name]["lateMotionContext"] = _late_motion_context(
                events, window, start_ms - clock_offset_ms, 1000 / reference)

    report: dict[str, Any] = {
        "label": bench.get("label", ""),
        "backend": bench.get("requestedBackend", ""),
        "fpsCap": fps_cap,
        "refreshHz": refresh_hz,
        "vsync": bool(bench.get("vsync", False)),
        "borderless": bool(bench.get("borderless", False)),
        "clockOffsetMs": clock_offset_ms,
        "overallPresentation": summarize_present_rows(measured_rows, target_fps, valid_capture=all(
            scene["captureStatus"] not in ("frame-count-mismatch", "no-overlap", "trace-gap")
            for scene in correlated_scenes.values()
        )),
        "vkDiag": parse_vkdiag_log(log_path),
        "scenes": correlated_scenes,
    }
    if out_json is not None:
        out_json.parent.mkdir(parents=True, exist_ok=True)
        out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    return report


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Correlate Ephemera BenchProbe results with PresentMon & VkDiag.")
    ap.add_argument("--bench", required=True, help="Path to bench-<label>-<backend>.json")
    ap.add_argument("--presentmon-csv", default="", help="Path to PresentMon CSV trace")
    ap.add_argument("--log", default="", help="Optional path to Minecraft latest.log for VkDiag correlation")
    ap.add_argument("--out", default="", help="Optional output JSON path")
    ap.add_argument("--clock-offset-ms", type=int, default=0, help="Add this verified offset to PresentMon timestamps")
    args = ap.parse_args(argv)

    bench_path = Path(args.bench)
    csv_path = Path(args.presentmon_csv) if args.presentmon_csv else None
    log_path = Path(args.log) if args.log else None
    out_path = Path(args.out) if args.out else None

    report = correlate_run(bench_path, csv_path, log_path, out_path, args.clock_offset_ms)
    for name, scene in report["scenes"].items():
        if scene.get("captureGaps"):
            longest = max(gap["durationMs"] for gap in scene["captureGaps"])
            print(f"Warning: {name} has missing trace data (largest gap {longest:.2f} ms). Display timing unavailable.")
        if scene["unfocusedFrames"]:
            print(f"Warning: {name} included {scene['unfocusedFrames']} unfocused frames.")
    ov = report["overallPresentation"]
    if ov["displayInterval"]["samples"]:
        disp = ov["displayInterval"]
        delta = ov["adjacentDisplayDeltaMs"]["p99"]
        variation = f"adjacent change p99={delta:.2f}ms | " if delta is not None else ""
        print(
            f"Presentation [{report['label']} {report['backend']}]: "
            f"complete display intervals={disp['samples']} (med {disp['medianMs']:.2f}ms, p99 {disp['p99Ms']:.2f}ms, max {disp['maxMs']:.2f}ms) | "
            f"dropped={ov['droppedCount']}/{ov['displayedCount'] + ov['droppedCount']} ({ov['droppedPct']:.2f}%) | "
            f"unknown={ov['unknownCount']} | {variation}mode changes={ov['presentModeChangeCount']} | modes={ov['presentModes']}"
        )
    else:
        pres = ov["presentInterval"]
        print(
            f"Presentation [{report['label']} {report['backend']}]: "
            f"present={pres['avgFps']:.1f} FPS (med {pres['medianMs']:.2f}ms, p99 {pres['p99Ms']:.2f}ms, 1%L {pres['onePercentLowFps']:.1f}; display tracking N/A) | "
            f"presents={ov['presentCount']} | modes={ov['presentModes']}"
        )
    vk = report["vkDiag"]
    if vk.get("samples", 0) > 0:
        print(
            f"VkDiag ({vk['mode']}): acq={vk['avgAcquireUs']}us qsub={vk['avgQueueSubmitUs']}us "
            f"waitSem={vk['avgWaitSemUs']}us pres={vk['avgPresentUs']}us"
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
