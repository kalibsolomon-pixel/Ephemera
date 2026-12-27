"""Unit tests for tools/bench/compare_versions.py fail-closed behavior."""
import json
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import compare_versions
import present_trace


def write_run(base: Path, subdir: str, filename: str, scenes: dict) -> None:
    d = base / subdir
    d.mkdir(parents=True, exist_ok=True)
    (d / filename).write_text(json.dumps({"scenes": scenes}), encoding="utf-8")


class AuroraBenchmarkTest(unittest.TestCase):
    def test_only_aurora_run_copies_disable_extra_overlays(self):
        with patch.dict("os.environ", LOCALAPPDATA=".", APPDATA="."):
            import run_bench
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            world = root / "world"
            world.mkdir()
            mod = root / "aurora-3.14.0.jar"
            mod.touch()
            with patch.object(run_bench, "DEFAULT_WORLD_SRC", world), patch.object(run_bench, "find_mod", return_value=mod):
                run_bench.prepare_run_dir(root / "aurora", [mod.name], "OPENGL")
                run_bench.prepare_run_dir(root / "standalone", [], "OPENGL")
            config = json.loads((root / "aurora/config/aurora.json").read_text())
            for key in ("armorHudEnabled", "crosshairEnabled", "keystrokesEnabled", "hitboxEnabled", "hitboxTargetEnabled"):
                self.assertFalse(config[key])
            self.assertFalse(any(layout["enabled"] for layout in config["moduleLayouts"].values()))
            self.assertNotIn("vanillaHudEnabled", config)
            self.assertFalse((root / "standalone/config/aurora.json").exists())


class PresentationHealthTest(unittest.TestCase):
    def test_repeated_presentation_stalls_and_input_handoffs_stop_crowd_sweep(self):
        with patch.dict("os.environ", LOCALAPPDATA=".", APPDATA="."):
            import run_bench
        slow = "(Ephemera/StallDiag) Frame stall 17.90ms: wStall=PRESENT(16.95ms,#215969)\n"
        handoff = "(Ephemera/StallDiag) Frame stall 10.40ms: pollDet(b=0) handoff=lost_elig\n"
        self.assertIsNone(run_bench.presentation_failure(slow + handoff, "pvp_crowd"))
        self.assertIsNone(run_bench.presentation_failure(slow * 4, "pvp_crowd"))
        self.assertIsNone(run_bench.presentation_failure((slow.replace("16.95", "1.25") + handoff) * 4, "pvp_crowd"))
        self.assertIsNone(run_bench.presentation_failure((slow + handoff) * 4, "motion"))
        self.assertIn("PRESENT", run_bench.presentation_failure((slow + handoff) * 4, "pvp_crowd"))

    def test_device_loss_or_dxgi_timeout_stops_any_suite(self):
        with patch.dict("os.environ", LOCALAPPDATA=".", APPDATA="."):
            import run_bench
        for message in ("GpuDeviceLossException: VK_ERROR_DEVICE_LOST: Failed to wait for semaphore",
                        "Present hr=0x887a0005", "Signal(before) hr=0x887A0006", "Signal(after) hr=0x887a0007",
                        "ID3D11Fence::GetCompletedValue returned UINT64_MAX (device removed)",
                        "Device removed during quiesceAndDrain",
                        "(Ephemera/VkDxgi) Vulkan->DXGI backpressure failed (Render thread backpressure wait exceeded 1s)"):
            with self.subTest(message=message):
                self.assertTrue(run_bench.presentation_failure(message, "default"))
        self.assertIsNone(run_bench.presentation_failure("Present hr=0x887a0001", "default"))

    def test_device_loss_keeps_earlier_results_and_never_launches_the_next_arm(self):
        with patch.dict("os.environ", LOCALAPPDATA=".", APPDATA="."):
            import run_bench
        first = {"scenes": {"terrain_vista_rd20": {"avgFps": 1000}}}
        with tempfile.TemporaryDirectory() as tmp:
            argv = ["run_bench.py", "--targets", "vanilla,ephemera,sodium", "--backends", "VULKAN", "--out", tmp]
            with patch.object(sys, "argv", argv), patch.object(run_bench, "run_one", side_effect=[
                    first, run_bench.PresentationFailure("VK_ERROR_DEVICE_LOST")]) as launch:
                with self.assertRaisesRegex(SystemExit, "VK_ERROR_DEVICE_LOST"):
                    run_bench.main()
            self.assertEqual(launch.call_count, 2)
            summary = json.loads((Path(tmp) / "summary.json").read_text())
            self.assertEqual(summary["vanilla_vulkan"], first)
            self.assertIn("VK_ERROR_DEVICE_LOST", summary["ephemera_vulkan"]["validationErrors"])


class MotionValidationTest(unittest.TestCase):
    @staticmethod
    def motion_scene():
        return {"unfocusedFrames": 0, "cameraTruncated": False, "samples": 60, "cameraSteps": 60,
                "mouseSampleInterval": {"samples": 60},
                "mouseSampleToCompletion": {"medianMs": 1.2, "tickSamples": 5, "normalSamples": 55},
                "interpolation": {"tickSamples": 5, "normalSamples": 55}}

    def test_pan_requires_a_complete_pair_for_every_frame_even_without_presentmon(self):
        with patch.dict("os.environ", LOCALAPPDATA=".", APPDATA="."):
            import run_bench
        scene = dict(self.motion_scene(), scriptedTurns=61, pairedTurns=61)
        run = {"scenes": {"camera_pan": scene}}
        self.assertFalse(run_bench.validation_errors(run, False))
        for field, value in (("scriptedTurns", 60), ("pairedTurns", 60), ("unfocusedFrames", 1),
                             ("cameraTruncated", True), ("cameraSteps", 59), ("mouseSampleToCompletion", {}),
                             ("mouseSampleToCompletion", {"tickSamples": 4, "normalSamples": 56}),
                             ("interpolation", {"normalSamples": 55}), ("mouseSampleInterval", {"samples": 59})):
            with self.subTest(field=field), patch.dict(scene, {field: value}):
                self.assertTrue(run_bench.validation_errors(run, False))

    def test_strict_mode_requires_focused_complete_presentation(self):
        with patch.dict("os.environ", LOCALAPPDATA=".", APPDATA="."):
            import run_bench
        scene = dict(self.motion_scene(), scriptedTurns=61, pairedTurns=61)
        run = {"scenes": {"camera_pan": scene}}
        self.assertFalse(run_bench.validation_errors(run, False))
        self.assertTrue(run_bench.validation_errors(run, True))
        display = {"displayInterval": {"samples": 60}, "unknownCount": 0}
        trace = {"captureStatus": "ok", "presentation": display}
        run["presentation"] = {"scenes": {"camera_pan": trace}}
        self.assertFalse(run_bench.validation_errors(run, True))
        for record, field, bad in [(scene, "unfocusedFrames", 1), (display, "unknownCount", 2),
                                   (trace, "captureStatus", "no-display-timing"),
                                   (display["displayInterval"], "samples", 0)]:
            with patch.dict(record, {field: bad}):
                self.assertTrue(run_bench.validation_errors(run, True))

    def test_combat_requires_input_movement_and_observed_damage(self):
        with patch.dict("os.environ", LOCALAPPDATA=".", APPDATA="."):
            import run_bench
        scene = {**self.motion_scene(), "syntheticReports": 8000, "cameraDistanceDegrees": 460, "travelXBlocks": 3,
                 "cameraReverseSteps": 20, "cameraStationarySteps": 2, "targetHurtTicks": 3,
                 "targetPositionPackets": 10, "targetMovingSamples": 25,
                 "unfocusedFrames": 0, "ungrabbedSamples": 0}
        run = {"scenes": {"combat": scene}}
        self.assertFalse(run_bench.validation_errors(run, False))
        for field in ("syntheticReports", "travelXBlocks", "cameraDistanceDegrees",
                      "mouseSampleToCompletion", "targetHurtTicks", "targetPositionPackets", "targetMovingSamples"):
            with patch.dict(scene, {field: 0}):
                self.assertTrue(run_bench.validation_errors(run, False))


class FrameCapTest(unittest.TestCase):
    def test_borderless_flip_override_preserves_cap_and_other_settings(self) -> None:
        with tempfile.TemporaryDirectory() as tmp, patch.dict("os.environ", LOCALAPPDATA=tmp, APPDATA=tmp):
            import run_bench
            root = Path(tmp)
            path = root / "config" / "ephemera.json"
            run_bench.configure_ephemera_cap(root, 240, disable_flip=True)
            self.assertIs(json.loads(path.read_text())["borderlessFlipOptimization"], False)
            path.write_text('{"other": 42, "borderlessFlipOptimization": true}')
            run_bench.configure_ephemera_cap(root, 237, disable_flip=True)
            self.assertEqual(json.loads(path.read_text()), {
                "other": 42, "borderlessFlipOptimization": False, "extendedFpsLimit": 237})
            with self.assertRaisesRegex(ValueError, "--borderless"):
                run_bench.run_one("ephemera", "VULKAN", root, 30, False, disable_flip=True)

    def test_exact_cap_storage_and_reset(self) -> None:
        with tempfile.TemporaryDirectory() as tmp, patch.dict("os.environ", LOCALAPPDATA=tmp, APPDATA=tmp):
            import run_bench
            root = Path(tmp)
            path = root / "config" / "ephemera.json"
            run_bench.configure_ephemera_cap(root, 0)
            self.assertFalse(path.exists())
            run_bench.configure_ephemera_cap(root, 237)
            self.assertEqual(json.loads(path.read_text()), {"extendedFpsLimit": 237})
            for fps, native, separate in [(237, 260, 237), (240, 240, 0), (260, 260, 260),
                                          (360, 260, 360), (0, 260, 0)]:
                self.assertEqual(native, run_bench.native_fps_setting(fps))
                run_bench.configure_ephemera_cap(root, fps)
                self.assertEqual(separate, json.loads(path.read_text())["extendedFpsLimit"])


class GarbageCollectorTest(unittest.TestCase):
    def test_runs_use_zgc_unless_asked_and_never_two_collectors(self) -> None:
        with tempfile.TemporaryDirectory() as tmp, patch.dict("os.environ", LOCALAPPDATA=tmp, APPDATA=tmp):
            import run_bench
            zgc = run_bench.jvm_arguments("zgc", "-Dephemera.bench.pollHz=125")
            self.assertTrue(zgc.startswith("-XX:+UseZGC "))
            self.assertTrue(zgc.endswith(" -Dephemera.bench.pollHz=125"))
            self.assertEqual("-XX:+UseG1GC", run_bench.jvm_arguments("g1"))
            for extra in ("-XX:+UseG1GC", "-Xmn1G -XX:+UseZGC", "-XX:+UseParallelGC"):
                with self.assertRaisesRegex(ValueError, "--gc"):
                    run_bench.jvm_arguments("zgc", extra)

    def test_versions_measured_with_different_collectors_are_not_compared(self) -> None:
        scenes = {"terrain_vista": {"avgFps": 500, "onePercentLowFps": 400}}
        g1, zgc = ["G1 Young Generation", "G1 Old Generation"], ["ZGC Minor Cycles", "ZGC Minor Pauses"]
        for old, new, expected in ((zgc, zgc, 0), (g1, zgc, 2), (None, zgc, 2), (None, None, 0)):
            with tempfile.TemporaryDirectory() as tmp:
                run = Path(tmp) / "vk-rep1"
                run.mkdir()
                for name, gc in (("bench-ephemera-vulkan.json", old), ("bench-ephemera-mc26.3-vulkan.json", new)):
                    data = {"scenes": scenes} | ({"garbageCollectors": gc} if gc else {})
                    (run / name).write_text(json.dumps(data), encoding="utf-8")
                self.assertEqual(expected, compare_versions.main([tmp, "--backends", "vulkan"]), (old, new))


class CompareVersionsTest(unittest.TestCase):
    def test_empty_directory_exits_with_missing_inputs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            rc = compare_versions.main([tmp])
            self.assertEqual(rc, 2)

    def test_missing_scene_in_263_exits_with_missing_inputs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            write_run(root, "gl-rep1", "bench-ephemera-opengl.json", {
                "terrain_vista": {"avgFps": 500, "onePercentLowFps": 400},
                "dense_crowd": {"avgFps": 300, "onePercentLowFps": 250},
            })
            write_run(root, "gl-rep1", "bench-ephemera-mc26.3-opengl.json", {
                "terrain_vista": {"avgFps": 510, "onePercentLowFps": 410},
                # dense_crowd missing
            })
            rc = compare_versions.main([str(root), "--backends", "opengl"])
            self.assertEqual(rc, 2)

    def test_complete_matrix_passing_exits_zero(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for tag, backend in [("gl", "opengl"), ("vk", "vulkan")]:
                for rep in (1, 2):
                    write_run(root, f"{tag}-rep{rep}", f"bench-ephemera-{backend}.json", {
                        "terrain_vista": {"avgFps": 500, "onePercentLowFps": 400},
                    })
                    write_run(root, f"{tag}-rep{rep}", f"bench-ephemera-mc26.3-{backend}.json", {
                        "terrain_vista": {"avgFps": 505, "onePercentLowFps": 402},
                    })
            rc = compare_versions.main([str(root), "--min-repeats", "2"])
            self.assertEqual(rc, 0)

    def test_complete_matrix_with_regression_exits_one(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            write_run(root, "vk-rep1", "bench-ephemera-vulkan.json", {
                "terrain_vista": {"avgFps": 500, "onePercentLowFps": 400},
            })
            write_run(root, "vk-rep1", "bench-ephemera-mc26.3-vulkan.json", {
                "terrain_vista": {"avgFps": 400, "onePercentLowFps": 395},
            })
            rc = compare_versions.main([str(root), "--backends", "vulkan"])
            self.assertEqual(rc, 1)


class PresentTraceTest(unittest.TestCase):
    def test_trace_gap_with_matching_frame_count_invalidates_display_summary(self):
        # PresentMon can restart after a pause and omit the hold while losing only one row.
        for duration, chain, expected in [(4, "A", "trace-gap"), (400, "A", "ok"), (4, "B", "ok")]:
            with self.subTest(duration=duration, chain=chain), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / "trace.csv"
                path.write_text(
                    "CPUStartDateTime,FrameTime,DisplayedTime,DisplayLatency,SwapChainAddress\n"
                    f"2026-11-23T12:00:01.000Z,{duration},{duration},3,A\n"
                    f"2026-11-23T12:00:01.400Z,4,4,3,{chain}\n"
                    f"2026-11-23T12:00:01.404Z,4,4,3,{chain}\n")
                start = present_trace.parse_presentmon_csv(path)[0]["epochMs"]
                bench = Path(tmp) / "run.json"
                bench.write_text(json.dumps({"fpsCap": 240, "scenes": {"flight": {
                    "samples": 3, "startEpochMs": start, "endEpochMs": start + 420,
                }}}))
                report = present_trace.correlate_run(bench, path)
                scene = report["scenes"]["flight"]
                self.assertEqual(scene["captureStatus"], expected)
                if expected == "trace-gap":
                    self.assertEqual(scene["captureGaps"], [{"startMs": 4, "durationMs": 396}])
                    self.assertEqual(scene["presentation"]["displayInterval"]["samples"], 0)
                    self.assertEqual(report["overallPresentation"]["displayInterval"]["samples"], 0)
                    self.assertNotIn("displayHolds", scene)
                elif duration == 400:
                    self.assertEqual(scene["displayHolds"][0]["durationMs"], 400)

    @staticmethod
    def age_rows():
        return [dict(epochMs=1000 + i, msUntilDisplayed=2, msBetweenDisplayChange=1,
                     dropped=False, swapchain="A", presentMode="Flip", forwardDisplayInterval=True)
                for i in range(16)]

    def test_uncapped_hold_reports_gpu_wait_separately_from_work(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / "trace.csv"
            path.write_text(
                "CPUStartDateTime,DisplayedTime,DisplayLatency,SwapChainAddress,GPUTime,GPUBusy,GPUWait\n"
                "2026-11-23T12:00:01.000Z,117,2,A,NA,NA,NA\n"
                "2026-11-23T12:00:01.001Z,4,118,A,117,1,116\n")
            start = present_trace.parse_presentmon_csv(path)[0]["epochMs"]
            bench = root / "run.json"
            bench.write_text(json.dumps({"refreshHz": 240, "scenes": {"pan": {
                "samples": 1, "startEpochMs": start, "endEpochMs": start + 150, "unfocusedFrames": 0,
            }}}))
            scene = present_trace.correlate_run(bench, path)["scenes"]["pan"]
            self.assertNotIn("longDisplayContext", scene)
            self.assertEqual(scene["unfocusedFrames"], 0)
            self.assertIsNone(scene["presentation"]["gpuRenderCompleteMs"]["median"])
            self.assertEqual(scene["presentation"]["gpuBusyMs"]["samples"], 1)
            hold, = scene["displayHolds"]
            self.assertEqual(hold["startMs"], 2)
            self.assertEqual(hold["durationMs"], 117)
            self.assertEqual(hold["nextPresent"]["gpuBusyMs"], 1)
            self.assertEqual(hold["nextPresent"]["gpuWaitMs"], 116)

    def test_hold_never_attaches_an_unrelated_present(self):
        for patch in (dict(dropped=None), dict(swapchain="B"), dict(msUntilDisplayed=3),
                      dict(sceneStart=True), dict(forwardDisplayInterval=False)):
            rows = self.age_rows()
            rows[1].update(patch)
            holds = present_trace._display_holds(rows[:2], 0.5, 1000)
            self.assertNotIn("nextPresent", holds[0], patch)
            self.assertNotIn("nextPresent", holds[-1])

    def test_hold_separates_late_present_from_late_display(self):
        for prefix in ("", "Ms"):
            with self.subTest(prefix=prefix), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / "trace.csv"
                path.write_text(
                    f"CPUStartDateTime,DisplayedTime,DisplayLatency,SwapChainAddress,{prefix}CPUBusy,{prefix}CPUWait\n"
                    "2026-11-23T12:00:01.000Z,8,5,A,3.7,0.3\n"
                    "2026-11-23T12:00:01.004Z,4,9,A,3.7,0.3\n"
                    "2026-11-23T12:00:01.008Z,8,9,A,3.7,0.3\n"
                    "2026-11-23T12:00:01.012Z,4,13,A,7.7,0.3\n")
                rows = present_trace.parse_presentmon_csv(path)
                first, second = present_trace._display_holds(rows, 4, rows[0]["epochMs"])
                self.assertEqual(first["cpuStartGapMs"], 4)
                self.assertEqual(first["displayLatencyChangeMs"], 4)
                self.assertEqual(first["estimatedPresentGapMs"], 4)
                self.assertEqual(second["estimatedPresentGapMs"], 8)
                self.assertIsNone(rows[0]["msInPresentApi"])
                summary = present_trace.summarize_present_rows(rows)
                self.assertEqual(summary["cpuWaitMs"]["samples"], 4)
                self.assertIsNone(summary["presentApiMs"]["median"])

    def test_hold_skips_present_estimate_with_missing_or_invalid_cpu_work(self):
        for busy in (None, -1, 10):
            rows = self.age_rows()[:2]
            rows[0]["cpuBusyMs"] = busy
            rows[1]["cpuBusyMs"] = 0.8
            hold = present_trace._display_holds(rows, 0.5, 1000)[0]
            self.assertEqual(hold["cpuStartGapMs"], 1)
            self.assertNotIn("estimatedPresentGapMs", hold)

    def test_short_long_display_pairs_require_two_confirmed_steady_present_gaps(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "trace.csv"
            path.write_text(
                "CPUStartDateTime,DisplayedTime,DisplayLatency,SwapChainAddress,CPUBusy,PresentMode\n"
                "2026-11-23T12:00:01.000Z,3.55,5,A,3.7,Composed\n"
                "2026-11-23T12:00:01.004Z,4.45,4.55,A,3.7,Independent\n"
                "2026-11-23T12:00:01.008Z,4,5,A,3.7,Composed\n")
            rows = present_trace.parse_presentmon_csv(path)
            def pairs(rows):
                return present_trace.summarize_present_rows(rows, 250)["steadyPresentPairs"]
            self.assertEqual(pairs(rows), dict(checked=1, uneven=1, unevenWithModeChange=1))
            for i, patch in [(0, dict(cpuBusyMs=None)), (1, dict(cpuBusyMs=3.4)),
                             (2, dict(msUntilDisplayed=6)), (1, dict(sceneStart=True)),
                             (1, dict(swapchain=None)), (2, dict(dropped=True))]:
                changed = [r.copy() for r in rows]
                changed[i].update(patch)
                self.assertEqual(pairs(changed)["checked"], 0, patch)

    def test_long_display_context_separates_missing_display_data_from_cpu_stalls(self):
        rows = self.age_rows()
        rows[4]["msBetweenDisplayChange"] = 2
        rows[5].update(msBetweenDisplayChange=None, dropped=None)
        rows[10]["msBetweenDisplayChange"] = 2
        rows[11]["epochMs"] += 0.3
        self.assertEqual(present_trace._long_display_context(rows, 1),
                         dict(checked=2, steadyCpuStarts=1, nextDisplayUnknown=1, steadyWithUnknown=1))
        rows[5]["dropped"] = True
        self.assertEqual(present_trace._long_display_context(rows, 1)["nextDisplayUnknown"], 0)

    def test_long_display_context_requires_an_unbroken_window_around_a_v2_interval(self):
        for i, patch in [(4, dict(forwardDisplayInterval=False)), (3, dict(swapchain="B")),
                         (5, dict(epochMs=None)), (6, dict(sceneStart=True)), (7, dict(epochMs=1006))]:
            rows = self.age_rows()
            rows[4]["msBetweenDisplayChange"] = 2
            rows[i].update(patch)
            self.assertEqual(present_trace._long_display_context(rows, 1)["checked"], 0, patch)

    def test_refresh_sampling_tracks_multiple_presents_per_period_and_intermediate_mode_changes(self):
        rows = self.age_rows()
        rows[5]["presentMode"] = "Composed"
        model = present_trace._refresh_frame_age(rows, 250)
        self.assertEqual(model["ageChangeMs"]["samples"], 24)
        self.assertEqual(model["ageChangeMs"]["p99"], 0)
        self.assertEqual(model["repeatedFrames"], 0)
        self.assertEqual(model["modeSwitchAgeChangeMs"]["samples"], 10)
        self.assertEqual(model["sameModeAgeChangeMs"]["samples"], 14)

    def test_refresh_sampling_detects_variable_age_with_perfect_display_spacing(self):
        rows = self.age_rows()
        for r in rows[4:8]:
            r["epochMs"] -= 0.75
            r["msUntilDisplayed"] += 0.75
        model = present_trace._refresh_frame_age(rows, 250)
        self.assertEqual(model["ageChangeMs"]["p99"], 0.75)
        self.assertEqual(model["latencyChangeMs"]["p99"], 0.75)
        self.assertEqual(model["holdChangeMs"]["p99"], 0)
        self.assertEqual(model["repeatedFrames"], 0)

    def test_refresh_sampling_of_a_held_image_keeps_display_latency_separate(self):
        rows = self.age_rows()
        rows[4]["msBetweenDisplayChange"] = 8
        del rows[5:12]
        model = present_trace._refresh_frame_age(rows, 250)
        self.assertEqual(model["repeatedFrames"], 8)
        self.assertEqual(model["latencyChangeMs"]["p99"], 0)
        self.assertEqual(model["holdChangeMs"], model["ageChangeMs"])

    def test_refresh_sampling_excludes_discontinuous_or_ambiguous_traces(self):
        for patch in (dict(swapchain="B"), dict(epochMs=1020), dict(msUntilDisplayed=None),
                      dict(dropped=None), dict(forwardDisplayInterval=False), dict(msBetweenDisplayChange=2)):
            rows = self.age_rows()
            rows[5].update(patch)
            self.assertEqual(present_trace._refresh_frame_age(rows, 250), {}, patch)

    def test_presentmon_single_digit_hours_preserve_clock_and_subseconds(self):
        for hour in (0, 5, 9):
            for suffix in ("", "Z", "-05:00"):
                expected = present_trace._parse_epoch_ms(f"2026-12-13T{hour:02}:19:13.834206{suffix}")
                self.assertIsNotNone(expected)
                actual = present_trace._parse_epoch_ms(f"2026-12-13 {hour}:19:13.834206200{suffix}")
                self.assertEqual(expected, actual)

    def test_display_intervals_crossing_scene_edges_do_not_count_as_stutters(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / "trace.csv"
            bench = root / "run.json"
            for duration, expected in [("DisplayedTime", 4.0), ("MsBetweenDisplayChange", 5.0)]:
                path.write_text(
                    f"CPUStartDateTime,FrameTime,DisplayLatency,{duration}\n"
                    "2026-11-23T12:00:00.000Z,4,1,4\n"
                    "2026-11-23T12:00:00.005Z,5,1,5\n"
                )
                start = present_trace.parse_presentmon_csv(path)[0]["epochMs"]
                bench.write_text(json.dumps({"fpsCap": 0, "refreshHz": 360, "scenes": {"pan": {
                    "samples": 2, "startEpochMs": start, "endEpochMs": start + 10,
                }}}))
                report = present_trace.correlate_run(bench, path)
                data = report["overallPresentation"]
                self.assertEqual(report["fpsCap"], 0)
                self.assertEqual(data["longDisplayCount"], int(expected > 1500 / 360))
                self.assertEqual(data["presentCount"], 2)
                self.assertEqual(data["displayInterval"]["samples"], 1)
                self.assertEqual(data["displayInterval"]["maxMs"], expected)

    def test_scene_end_excludes_teardown_latency_but_keeps_the_last_visible_image(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / "trace.csv"
            path.write_text(
                "CPUStartDateTime,FrameTime,DisplayLatency,DisplayedTime,AnimationError\n"
                "2026-11-23T12:00:00.000Z,4,4,5,0.1\n"
                "2026-11-23T12:00:00.004Z,4,5,17,0.2\n"
                "2026-11-23T12:00:00.008Z,4,18,3,13\n"
            )
            start = present_trace.parse_presentmon_csv(path)[0]["epochMs"]
            bench = root / "run.json"
            bench.write_text(json.dumps({"scenes": {"pan": {
                "samples": 3, "startEpochMs": start, "endEpochMs": start + 10,
            }}}))
            result = present_trace.correlate_run(bench, path)["overallPresentation"]
            self.assertEqual(result["displayedCount"], 3)
            self.assertEqual(result["displayInterval"]["samples"], 1)
            self.assertEqual(result["displayLatencyMs"]["p99"], 5)
            self.assertEqual(result["absoluteAnimationErrorMs"]["samples"], 2)

    def test_late_motion_uses_nearby_present_rows_only_with_verified_coverage(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / "trace.csv"
            path.write_text(
                "CPUStartDateTime,FrameTime,DisplayedTime,PresentMode,SwapChainAddress\n"
                "2026-11-23T12:00:01.000Z,12,12,Flip,A\n"
                "2026-11-23T12:00:01.012Z,4,4,Flip,A\n"
                "2026-11-23T12:00:01.016Z,4,6,Composed,A\n"
                "2026-11-23T12:00:01.020Z,10,4,Composed,B\n"
                "2026-11-23T12:00:01.030Z,4,11,Flip,B\n"
            )
            start = present_trace.parse_presentmon_csv(path)[0]["epochMs"] + 3_600_000
            bench = root / "run.json"
            for samples in (4, 200):
                bench.write_text(json.dumps({"fpsCap": 250, "scenes": {"pan": {
                    "samples": samples, "unfocusedFrames": 2, "startEpochMs": start, "endEpochMs": start + 40,
                    "lateMotion": {"events": [{"intervalMs": 6, "endMs": 20}]},
                }}}))
                scene = present_trace.correlate_run(bench, path, clock_offset_ms=3_600_000)["scenes"]["pan"]
                self.assertEqual(scene["unfocusedFrames"], 2)
                if samples == 200:
                    self.assertNotIn("lateMotionContext", scene)
                    self.assertNotIn("longDisplayContext", scene)
                else:
                    self.assertEqual(scene["longDisplayContext"]["checked"], 0)
                    event = scene["lateMotionContext"][0]
                    self.assertEqual(event["nearbyPresents"], 3)
                    self.assertEqual(event["modeChanges"], 1)
                    self.assertEqual(event["maxDisplayIntervalMs"], 6)

            # Unlimited runs can supply an explicit display reference for late motion.
            bench.write_text(json.dumps({"fpsCap": 0, "refreshHz": 250, "scenes": {"pan": {
                "samples": 4, "startEpochMs": start, "endEpochMs": start + 40,
                "lateMotionReferenceHz": 250,
                "lateMotion": {"events": [{"intervalMs": 6, "endMs": 20, "completionToInputMs": 4}]},
            }}}))
            scene = present_trace.correlate_run(bench, path, clock_offset_ms=3_600_000)["scenes"]["pan"]
            event, = scene["lateMotionContext"]
            self.assertEqual(event["nearbyPresents"], 3)
            self.assertEqual(event["completionToInputMs"], 4)

    def test_only_measured_frames_contribute_after_clock_correction(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / "trace.csv"
            path.write_text(
                "CPUStartDateTime,FrameTime,DisplayedTime\n"
                "2026-11-23T12:00:00Z,90,90\n"
                "2026-11-23T12:00:01Z,4.167,4.167\n"
                "2026-11-23T12:00:02Z,120,120\n"
            )
            start = present_trace.parse_presentmon_csv(path)[1]["epochMs"] + 3_600_000
            bench = root / "run.json"
            bench.write_text(json.dumps({"scenes": {"pan": {
                "samples": 1, "startEpochMs": start, "endEpochMs": start + 1000,
            }}}))
            report = present_trace.correlate_run(bench, path, clock_offset_ms=3_600_000)
            self.assertEqual(report["scenes"]["pan"]["captureStatus"], "ok")
            ov = report["overallPresentation"]
            self.assertEqual(ov["presentCount"], 1)
            self.assertEqual(ov["displayInterval"]["maxMs"], 4.167)

    def test_distinguishes_unknown_frames_from_drops_and_measures_motion_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "present.csv"
            path.write_text(
                "FrameTime,DisplayedTime,AnimationError,DisplayLatency,AllowsTearing\n"
                "4.166,4.166,-0.8,4.5,1\n"
                "4.166,8.332,0.1,4.5,1\n"
                "4.166,NA,NA,NA,0\n"
                "4.166,0,NA,NA,0\n"
            )
            summary = present_trace.summarize_present_rows(present_trace.parse_presentmon_csv(path), 240)
            self.assertEqual(summary["displayedCount"], 2)
            self.assertEqual(summary["unknownCount"], 1)
            self.assertEqual(summary["droppedCount"], 1)
            self.assertEqual(summary["absoluteAnimationErrorMs"]["p99"], 0.8)
            self.assertEqual(summary["tearingAllowedCount"], 2)
            self.assertEqual(summary["longDisplayCount"], 1)

    def test_adjacent_display_intervals_detect_judder_at_constant_frame_time(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "trace.csv"
            path.write_text("FrameTime,DisplayedTime\n4,3.5\n4,4.5\n4,NA\n4,8\n4,0\n4,4\n")
            rows = present_trace.parse_presentmon_csv(path)
            summary = present_trace.summarize_present_rows(rows, 250)
            self.assertEqual(summary["presentInterval"]["p99Ms"], 4)
            delta = summary["adjacentDisplayDeltaMs"]
            self.assertEqual(delta["samples"], 1)
            self.assertEqual(delta["p99"], 1)
            invalid = present_trace.summarize_present_rows(rows, 250, valid_capture=False)
            self.assertIsNone(invalid["adjacentDisplayDeltaMs"]["p99"])

    def test_adjacent_display_intervals_never_bridge_different_scenes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / "trace.csv"
            path.write_text("CPUStartDateTime,FrameTime,DisplayedTime\n"
                            "2026-11-23T13:00:00Z,4,4\n2026-11-23T13:00:01Z,4,8\n")
            start = present_trace.parse_presentmon_csv(path)[0]["epochMs"]
            bench = root / "run.json"
            bench.write_text(json.dumps({"scenes": {
                "pan": {"startEpochMs": start, "endEpochMs": start + 50},
                "flight": {"startEpochMs": start + 1000, "endEpochMs": start + 1050},
            }}))
            ov = present_trace.correlate_run(bench, path)["overallPresentation"]
            self.assertEqual(ov["displayInterval"]["samples"], 2)
            self.assertEqual(ov["adjacentDisplayDeltaMs"]["samples"], 0)

    def test_mode_changes_keep_visible_judder_but_exclude_separate_swapchains(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "trace.csv"
            path.write_text("SwapChainAddress,DisplayedTime,PresentMode\n"
                            "A,4,Flip\nA,3,Flip\nA,5,Composed\nB,12,Flip\n")
            summary = present_trace.summarize_present_rows(present_trace.parse_presentmon_csv(path))
            self.assertEqual(summary["adjacentDisplayDeltaMs"]["samples"], 2)
            self.assertEqual(summary["adjacentDisplayDeltaMs"]["p99"], 2)
            self.assertEqual(summary["presentModeChangeCount"], 1)

    def test_mode_attribution_checks_both_ends_of_both_intervals(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "trace.csv"
            for field, durations in (("DisplayedTime", [3, 5, 4, 4, 12]),
                                     ("MsBetweenDisplayChange", [12, 3, 5, 4, 4])):
                path.write_text(f"SwapChainAddress,{field},PresentMode\n" + "".join(
                    f"A,{ms},{mode}\n" for ms, mode in zip(durations, ["Flip", "Overlay", "Flip", "Flip", "Flip"])))
                rows = present_trace.parse_presentmon_csv(path)
                summary = present_trace.summarize_present_rows(rows)
                self.assertEqual(summary["adjacentDisplayDeltaMs"]["samples"], 4)
                self.assertEqual(summary["sameModeAdjacentDeltaMs"]["samples"], 1)
                self.assertEqual(summary["sameModeAdjacentDeltaMs"]["p99"], 0)
                self.assertEqual(summary["modeSwitchAdjacentDeltaMs"]["samples"], 2)
                self.assertEqual(summary["modeSwitchAdjacentDeltaMs"]["p99"], 2)
                for attr, value in (("sceneStart", True), ("swapchain", "B"), ("dropped", True),
                                    ("presentMode", "Unknown")):
                    split = rows.copy()
                    split[2] = dict(rows[2], **{attr: value})
                    result = present_trace.summarize_present_rows(split)
                    self.assertEqual(result["modeSwitchAdjacentDeltaMs"]["samples"], 0)
                    self.assertEqual(result["sameModeAdjacentDeltaMs"]["samples"], int(attr == "sceneStart"))

    def test_untracked_presents_are_never_reported_as_late_displayed_frames(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "present.csv"
            path.write_text("FrameTime,DisplayedTime,WasBatched\n16,NA,1\n")
            summary = present_trace.summarize_present_rows(present_trace.parse_presentmon_csv(path), 240)
            self.assertFalse(summary["displayTrackingAvailable"])
            self.assertNotIn("lateDisplayedCount", summary)

    def test_sparse_trace_cannot_stand_in_for_gameplay(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / "trace.csv"
            path.write_text(
                "CPUStartDateTime,FrameTime,DisplayedTime\n"
                "2026-11-23T13:00:00Z,4.167,4.167\n"
                "2026-11-23T13:00:01Z,4.167,4.167\n"
            )
            start = present_trace.parse_presentmon_csv(path)[0]["epochMs"]
            bench = root / "run.json"
            bench.write_text(json.dumps({"scenes": {"pan": {
                "samples": 240, "startEpochMs": start, "endEpochMs": start + 1000,
            }}}))
            sc = present_trace.correlate_run(bench, path)["scenes"]["pan"]
            self.assertFalse(sc["presentation"]["displayTrackingAvailable"])
            self.assertEqual(sc["presentation"]["displayInterval"]["samples"], 0)
            self.assertEqual(sc["presentation"]["presentCount"], 1)
            self.assertEqual(sc["captureStatus"], "frame-count-mismatch")

    def test_parses_presentmon_csv_and_correlates_scene_windows_and_vkdiag(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            csv_path = root / "trace.csv"
            # Two displayed frames + one dropped frame in scene1 window
            csv_path.write_text(
                "Application,ProcessID,SwapChainAddress,PresentRuntime,SyncInterval,PresentFlags,AllowsTearing,PresentMode,CPUStartTime,MsBetweenPresents,MsInPresentAPI,MsBetweenDisplayChange,MsUntilRenderComplete,MsUntilDisplayed\n"
                "javaw.exe,1234,0x1,Vulkan,0,0,1,Hardware: Independent Flip,2026-11-23 13:00:01.000000,4.16,0.12,4.16,1.50,5.20\n"
                "javaw.exe,1234,0x1,Vulkan,0,0,1,Hardware: Independent Flip,2026-11-23 13:00:01.004160,4.20,0.15,4.20,1.60,5.40\n"
                "javaw.exe,1234,0x1,Vulkan,0,0,1,Hardware: Independent Flip,2026-11-23 13:00:01.008360,4.18,0.11,0.00,1.40,0.00\n",
                encoding="utf-8",
            )
            rows = present_trace.parse_presentmon_csv(csv_path)
            self.assertEqual(len(rows), 3)
            self.assertIsNotNone(rows[0]["epochMs"])
            start_ms = int(rows[0]["epochMs"]) - 5
            end_ms = int(rows[2]["epochMs"]) + 5

            bench_path = root / "bench-ephemera-vulkan.json"
            bench_path.write_text(
                json.dumps({
                    "label": "ephemera",
                    "requestedBackend": "VULKAN",
                    "fpsCap": 240,
                    "vsync": False,
                    "borderless": True,
                    "scenes": {
                        "chunk_flight_load": {
                            "avgFps": 240.0,
                            "medianMs": 4.16,
                            "p99Ms": 4.30,
                            "maxMs": 4.50,
                            "onePercentLowFps": 232.0,
                            "renderMedianMs": 1.45,
                            "renderP99Ms": 1.90,
                            "lateFramePct": 0.0,
                            "startEpochMs": start_ms,
                            "endEpochMs": end_ms,
                        }
                    },
                }),
                encoding="utf-8",
            )
            log_path = root / "latest.log"
            log_path.write_text(
                "[13:00:01] [Render thread/INFO]: VkDiag [ASYNC]: fps=240.0 frame=4166us | render=1400us acq=45us blit=120us qsub=80us waitSem=15us pres=30us | worker[sub=75us pres=25us acq=40us]\n",
                encoding="utf-8",
            )
            out_path = root / "presentation.json"
            report = present_trace.correlate_run(bench_path, csv_path, log_path, out_path)
            self.assertTrue(out_path.is_file())
            ov = report["overallPresentation"]
            self.assertEqual(ov["presentCount"], 3)
            self.assertEqual(ov["displayedCount"], 2)
            self.assertEqual(ov["droppedCount"], 1)
            self.assertEqual(ov["presentModes"], {"Hardware: Independent Flip": 3})
            self.assertGreater(ov["displayInterval"]["avgFps"], 230.0)
            self.assertEqual(report["scenes"]["chunk_flight_load"]["presentation"]["displayedCount"], 2)
            self.assertEqual(report["vkDiag"]["samples"], 1)
            self.assertEqual(report["vkDiag"]["avgAcquireUs"], 45.0)
            self.assertEqual(report["vkDiag"]["avgWaitSemUs"], 15.0)


if __name__ == "__main__":
    unittest.main()
