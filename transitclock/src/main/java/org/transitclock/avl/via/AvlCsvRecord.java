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

package org.transitclock.avl.via;

import org.apache.commons.csv.CSVRecord;
import org.transitclock.db.structs.AvlReport;
import org.transitclock.db.structs.AvlReport.AssignmentType;
import org.transitclock.utils.Time;
import org.transitclock.utils.csv.CsvBase;

import java.text.ParseException;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.regex.Pattern;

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

	private static final Pattern EPOCH_MILLIS_PATTERN = Pattern.compile("-?\\d+");

	/********************** Member Functions **************************/

	private AvlCsvRecord(CSVRecord record, String fileName) {
		super(record, false, fileName);
	}

	private double parseRequiredCoordinate(String value, String columnName) {
		if (value == null) {
			throw new NumberFormatException(
					"Missing required " + columnName + " value in file \""
							+ getFileName() + "\" at line " + getLineNumber());
		}
		try {
			return Double.parseDouble(value);
		} catch (NumberFormatException e) {
			throw new NumberFormatException(
					"Invalid " + columnName + " value \"" + value
							+ "\" in file \"" + getFileName() + "\" at line "
							+ getLineNumber());
		}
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
		String vehicleId = avlCsvRecord.getRequiredValue(record, "vehicleid");

		String timeStr = avlCsvRecord.getRequiredValue(record, "time");

		// 2017-01-09 02:19:46		
		SimpleDateFormat dateFormatter=new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
		dateFormatter.setLenient(false);
		
		// Process time
		long time = 0L;
		if (EPOCH_MILLIS_PATTERN.matcher(timeStr).matches()) {
			try {
				time = Long.parseLong(timeStr);
			} catch (NumberFormatException e) {
				throw new ParseException(
						"Invalid epoch millisecond value \"" + timeStr
								+ "\" in file \"" + fileName + "\" at line "
								+ avlCsvRecord.getLineNumber(),
						0);
			}
		} else {
			ParsePosition pos = new ParsePosition(0);
			Date parsedDate = dateFormatter.parse(timeStr, pos);
			if (parsedDate == null) {
				throw new ParseException(
						"Unparseable date \"" + timeStr + "\" in file \"" + fileName
								+ "\" at line " + avlCsvRecord.getLineNumber(),
						pos.getErrorIndex());
			}
			if (pos.getIndex() != timeStr.length()) {
				throw new ParseException(
						"Unexpected trailing characters in date \"" + timeStr
								+ "\" in file \"" + fileName + "\" at line "
								+ avlCsvRecord.getLineNumber(),
						pos.getIndex());
			}
			time = parsedDate.getTime();
		}
										
		String latStr = avlCsvRecord.getRequiredValue(record, "latitude");
		double lat = avlCsvRecord.parseRequiredCoordinate(latStr, "latitude");

		String lonStr = avlCsvRecord.getRequiredValue(record, "longitude");
		double lon = avlCsvRecord.parseRequiredCoordinate(lonStr, "longitude");

		return org.transitclock.avl.AvlCsvRecord.buildAvlReport(
				name -> avlCsvRecord.getOptionalValue(record, name),
				vehicleId, time, lat, lon);
	}
	
}
