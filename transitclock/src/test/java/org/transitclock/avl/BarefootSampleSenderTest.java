package org.transitclock.avl;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.TimeZone;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.transitclock.db.structs.AvlReport;

public class BarefootSampleSenderTest {

	private TimeZone originalTimeZone;

	@Before
	public void setUp() {
		originalTimeZone = TimeZone.getDefault();
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
	}

	@After
	public void tearDown() {
		TimeZone.setDefault(originalTimeZone);
	}

	@Test
	public void buildSample_formatsIdTimestampAndWktPoint() {
		long epochMs = Instant.parse("2026-06-01T12:34:56Z").toEpochMilli();
		AvlReport report = new AvlReport("veh-42", epochMs, 29.4241, -98.4936, "CSV");

		JSONObject sample = BarefootSampleSender.buildSample(report);

		assertThat(sample.getString("id")).isEqualTo("veh-42");
		assertThat(sample.getString("time")).isEqualTo("2026-06-01 12:34:56+0000");
		assertThat(sample.getString("point")).isEqualTo("POINT(-98.4936 29.4241)");
	}
}
