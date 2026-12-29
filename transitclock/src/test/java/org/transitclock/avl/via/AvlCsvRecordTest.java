package org.transitclock.avl.via;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.StringReader;
import java.text.ParseException;
import java.time.Instant;
import java.util.TimeZone;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVRecord;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.transitclock.db.structs.AvlReport;

public class AvlCsvRecordTest {

	private static final String TEST_FILE = "via-test.csv";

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
	public void getAvlReport_rejectsInvalidCalendarDate() throws Exception {
		CSVRecord record = parseSingleRecord("v1", "2026-02-30 08:30:00", "29.42", "-98.49");

		assertThatThrownBy(() -> AvlCsvRecord.getAvlReport(record, TEST_FILE))
				.isInstanceOf(ParseException.class)
				.hasMessageContaining("2026-02-30 08:30:00");
	}

	@Test
	public void getAvlReport_parsesNoonAsNoonIn24HourClock() throws Exception {
		CSVRecord record = parseSingleRecord("v1", "2026-06-01 12:34:00", "29.42", "-98.49");

		AvlReport report = AvlCsvRecord.getAvlReport(record, TEST_FILE);

		assertThat(report.getTime())
				.isEqualTo(Instant.parse("2026-06-01T12:34:00Z").toEpochMilli());
	}

	@Test
	public void getAvlReport_parsesMidnightIn24HourClock() throws Exception {
		CSVRecord record = parseSingleRecord("v1", "2026-06-01 00:34:00", "29.42", "-98.49");

		AvlReport report = AvlCsvRecord.getAvlReport(record, TEST_FILE);

		assertThat(report.getTime())
				.isEqualTo(Instant.parse("2026-06-01T00:34:00Z").toEpochMilli());
	}

	@Test
	public void getAvlReport_parsesEpochMilliseconds() throws Exception {
		long expectedEpochMs = 1767225600000L;
		CSVRecord record = parseSingleRecord("v1", Long.toString(expectedEpochMs), "29.42", "-98.49");

		AvlReport report = AvlCsvRecord.getAvlReport(record, TEST_FILE);

		assertThat(report.getTime()).isEqualTo(expectedEpochMs);
	}

	@Test
	public void getAvlReport_rejectsTrailingCharactersInTime() throws Exception {
		CSVRecord record = parseSingleRecord("v1", "2026-06-01 03:45:00junk", "29.42", "-98.49");

		assertThatThrownBy(() -> AvlCsvRecord.getAvlReport(record, TEST_FILE))
				.isInstanceOf(ParseException.class)
				.hasMessageContaining("trailing characters");
	}

	@Test
	public void getAvlReport_rejectsInvalidLatitudeAndLongitudeConsistently() throws Exception {
		CSVRecord badLat = parseSingleRecord("v1", "2026-06-01 03:45:00", "not-a-lat", "-98.49");
		CSVRecord badLon = parseSingleRecord("v1", "2026-06-01 03:45:00", "29.42", "not-a-lon");

		assertThatThrownBy(() -> AvlCsvRecord.getAvlReport(badLat, TEST_FILE))
				.isInstanceOf(NumberFormatException.class)
				.hasMessageContaining("latitude")
				.hasMessageContaining("not-a-lat")
				.hasMessageContaining(TEST_FILE)
				.hasMessageContaining("line 1");

		assertThatThrownBy(() -> AvlCsvRecord.getAvlReport(badLon, TEST_FILE))
				.isInstanceOf(NumberFormatException.class)
				.hasMessageContaining("longitude")
				.hasMessageContaining("not-a-lon")
				.hasMessageContaining(TEST_FILE)
				.hasMessageContaining("line 1");
	}

	private static CSVRecord parseSingleRecord(
			String vehicleId, String time, String latitude, String longitude) throws IOException {
		String csv = "vehicleid,time,latitude,longitude\n"
				+ vehicleId + "," + time + "," + latitude + "," + longitude + "\n";
		return CSVFormat.DEFAULT.withHeader()
				.parse(new StringReader(csv))
				.getRecords()
				.get(0);
	}
}
