package com.ephemera.ui;

import com.ephemera.core.diagnostics.StutterRecorder;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StutterReportTest {
	@Test
	void distinguishesPinnedDataFromCurrentGameplayAndOmitsMissingProbes() {
		var capture = new StutterRecorder.Capture(30, 2, List.of(
			new StutterRecorder.Hitch(5, 45, true, 10, 8, 7, 6, 11),
			new StutterRecorder.Hitch(2, 20, false, 0, 0, 0, 0, -1)));
		String report = SettingsTab.captureReport(capture, true);
		assertTrue(report.startsWith("Pinned recording (30.0 s), 2 long frames"));
		assertTrue(report.contains("GC observed | packets 10.00 ms | terrain 8.00 ms"));
		assertTrue(report.contains("image wait 7.00 ms | pipeline compilation 6.00 ms | input age 11.00 ms"));
		assertTrue(report.contains("20.00 ms | no clear contributor"));
		assertFalse(report.contains("-1.00 ms"));
		assertTrue(SettingsTab.captureReport(capture, false).startsWith("Recent recording"));
	}
}
