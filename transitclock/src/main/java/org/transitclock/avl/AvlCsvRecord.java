/*
 * This file is part of Transitime.org
 * 
 * Transitime.org is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License (GPL) as published by
 * the Free Software Foundation, either version 3 of the License, or
 * any later version.
 *
 * Transitime.org is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Transitime.org .  If not, see <http://www.gnu.org/licenses/>.
 */

package org.transitclock.avl;

import org.apache.commons.csv.CSVRecord;
import org.transitclock.db.structs.AvlReport;
import org.transitclock.db.structs.AvlReport.AssignmentType;
import org.transitclock.utils.Time;
import org.transitclock.utils.csv.CsvBase;

import java.text.ParseException;
import java.util.function.Function;

/**
 * Represents a single record in a CSV file containing AVL data.
 * <p>
 * CSV columns include vehicleId, time (in epoch msec or as date string as in
 * "9-14-2015 12:53:01"), latitude, longitude, speed (optional), heading
 * (optional), assignmentId, and assignmentType (optional, but can be BLOCK_ID,
 * ROUTE_ID, TRIP_ID, or TRIP_SHORT_NAME).
 *
 * @author SkiBu Smith
 *
 */
public class AvlCsvRecord extends CsvBase {

	/********************** Member Functions **************************/

	private AvlCsvRecord(CSVRecord record, String fileName) {
		super(record, false, fileName);
	}
	
	/**
	 * Returns AvlReport that the line in the CSV file represents.
	 * <p>
	 * CSV columns include vehicleId, time (in epoch msec or as date string as
	 * in "9-14-2015 12:53:01"), latitude, longitude, speed (optional), heading
	 * (optional), assignmentId, and assignmentType (optional, but can be
	 * BLOCK_ID, ROUTE_ID, TRIP_ID, or TRIP_SHORT_NAME).
	 * 
	 * @param record
	 * @param fileName
	 * @return AvlReport, or null if could not be parsed.
	 */
	public static AvlReport getAvlReport(CSVRecord record, String fileName)
			throws ParseException {
		AvlCsvRecord avlCsvRecord = new AvlCsvRecord(record, fileName);

		// Obtain the required values
		String vehicleId = avlCsvRecord.getRequiredValue(record, "vehicleId");

		String timeStr = avlCsvRecord.getRequiredValue(record, "time");

		// Process time
		long time = 0L;
		if (timeStr.contains(":")) {
			// Time is in the format "MM-dd-yyyy HH:mm:ss z" then use Time.parse()
			time = Time.parse(timeStr).getTime();
		} else {
			// Time is already an epoch time long
			time = Long.parseLong(timeStr);
		}
								
		String latStr = avlCsvRecord.getRequiredValue(record, "latitude");
		double lat=Double.NaN;
		try {
			lat = Double.parseDouble(latStr);
		} catch (Exception e) {
			// TODO Auto-generated catch block
			e.printStackTrace();
		}

		String lonStr = avlCsvRecord.getRequiredValue(record, "longitude");
		double lon = Double.parseDouble(lonStr);

		return buildAvlReport(
				name -> avlCsvRecord.getOptionalValue(record, name),
				vehicleId, time, lat, lon);
	}

	public static AvlReport buildAvlReport(
			Function<String, String> optionalValue,
			String vehicleId,
			long time,
			double lat,
			double lon) {
		String speedStr = optionalValue.apply("speed");
		float speed = speedStr == null ? Float.NaN : Float.parseFloat(speedStr);

		String headingStr = optionalValue.apply("heading");
		float heading = headingStr == null ?
				Float.NaN : Float.parseFloat(headingStr);

		// Obtain the optional values
		String leadVehicleId = optionalValue.apply("leadVehicleId");
		String driverId = optionalValue.apply("driverId");
		String licensePlate = optionalValue.apply("licensePlate");

		String passengerFullnessStr = optionalValue.apply("passengerFullness");
		float passengerFullness = passengerFullnessStr == null ?
				Float.NaN : Float.parseFloat(passengerFullnessStr);

		String passengerCountStr = optionalValue.apply("passengerCount");
		Integer passengerCount = passengerCountStr == null ?
				null : Integer.parseInt(passengerCountStr);

		// Create the avlReport
		AvlReport avlReport =
				new AvlReport(vehicleId, time, lat, lon, speed, heading, "CSV",
						leadVehicleId, driverId, licensePlate, passengerCount,
						passengerFullness);

		// Assignment info
		String assignmentId = optionalValue.apply("assignmentId");
		String assignmentTypeStr = optionalValue.apply("assignmentType");
		AssignmentType assignmentType;
		if (assignmentId != null && assignmentTypeStr != null) {
			if (assignmentTypeStr.equals("BLOCK_ID"))
				assignmentType = AssignmentType.BLOCK_ID;
			else if (assignmentTypeStr.equals("ROUTE_ID"))
				assignmentType = AssignmentType.ROUTE_ID;
			else if (assignmentTypeStr.equals("TRIP_ID"))
				assignmentType = AssignmentType.TRIP_ID;
			else if (assignmentTypeStr.equals("TRIP_SHORT_NAME"))
				assignmentType = AssignmentType.TRIP_SHORT_NAME;
			else
				assignmentType = AssignmentType.UNSET;
			avlReport.setAssignment(assignmentId, assignmentType);
		}

		return avlReport;
	}
	
}
