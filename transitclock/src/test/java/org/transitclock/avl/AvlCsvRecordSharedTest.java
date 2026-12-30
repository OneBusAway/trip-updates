package org.transitclock.avl;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.StringReader;
import java.util.TimeZone;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVRecord;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.transitclock.db.structs.AvlReport;
import org.transitclock.db.structs.AvlReport.AssignmentType;

public class AvlCsvRecordSharedTest {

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
	public void avlAndViaRecordsProduceIdenticalFieldsForSharedColumns() throws Exception {
		CSVRecord avlRec = parseSingle(
				"vehicleId,time,latitude,longitude,speed,heading,leadVehicleId,driverId,licensePlate,passengerFullness,passengerCount,assignmentId,assignmentType\n"
						+ "v1,1767225600000,29.42,-98.49,12.5,180.0,lead1,drv1,ABC123,0.75,18,blk1,BLOCK_ID\n");
		CSVRecord viaRec = parseSingle(
				"vehicleid,time,latitude,longitude,speed,heading,leadVehicleId,driverId,licensePlate,passengerFullness,passengerCount,assignmentId,assignmentType\n"
						+ "v1,1767225600000,29.42,-98.49,12.5,180.0,lead1,drv1,ABC123,0.75,18,blk1,BLOCK_ID\n");

		AvlReport avlReport = AvlCsvRecord.getAvlReport(avlRec, "avl.csv");
		AvlReport viaReport = org.transitclock.avl.via.AvlCsvRecord.getAvlReport(viaRec, "via.csv");

		assertThat(viaReport.getVehicleId()).isEqualTo(avlReport.getVehicleId());
		assertThat(viaReport.getTime()).isEqualTo(avlReport.getTime());
		assertThat(viaReport.getLat()).isEqualTo(avlReport.getLat());
		assertThat(viaReport.getLon()).isEqualTo(avlReport.getLon());
		assertThat(viaReport.getSpeed()).isEqualTo(avlReport.getSpeed());
		assertThat(viaReport.getHeading()).isEqualTo(avlReport.getHeading());
		assertThat(viaReport.getSource()).isEqualTo("CSV");
		assertThat(viaReport.getLeadVehicleId()).isEqualTo("lead1");
		assertThat(viaReport.getDriverId()).isEqualTo("drv1");
		assertThat(viaReport.getLicensePlate()).isEqualTo("ABC123");
		assertThat(viaReport.getPassengerFullness()).isEqualTo(0.75f);
		assertThat(viaReport.getPassengerCount()).isEqualTo(18);
		assertThat(viaReport.getAssignmentId()).isEqualTo("blk1");
		assertThat(viaReport.getAssignmentType()).isEqualTo(AssignmentType.BLOCK_ID);
	}

	@Test
	public void buildAvlReport_mapsUnknownAssignmentTypeToUnset() throws Exception {
		CSVRecord rec = parseSingle(
				"vehicleId,time,latitude,longitude,assignmentId,assignmentType\n"
						+ "v2,1767225600000,29.42,-98.49,x1,UNKNOWN_TYPE\n");

		AvlReport report = AvlCsvRecord.getAvlReport(rec, "avl.csv");

		assertThat(report.getAssignmentId()).isEqualTo("x1");
		assertThat(report.getAssignmentType()).isEqualTo(AssignmentType.UNSET);
		assertThat(report.getSpeed()).isNaN();
		assertThat(report.getHeading()).isNaN();
		assertThat(report.getPassengerFullness()).isNaN();
		assertThat(report.getPassengerCount()).isEqualTo(-1);
	}

	private static CSVRecord parseSingle(String csv) throws IOException {
		return CSVFormat.DEFAULT.withHeader()
				.parse(new StringReader(csv))
				.getRecords()
				.get(0);
	}
}
