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

package org.transitclock.core;

import java.util.Date;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.transitclock.applications.Core;
import org.transitclock.db.structs.Block;
import org.transitclock.db.structs.ScheduleTime;
import org.transitclock.db.structs.StopPath;
import org.transitclock.db.structs.Trip;
import org.transitclock.utils.Time;

/**
 * For determining the real-time schedule adherence for a predictable vehicle.
 *
 * @author SkiBu Smith
 *
 */
public class RealTimeSchedAdhProcessor {

	private static final Logger logger = 
			LoggerFactory.getLogger(RealTimeSchedAdhProcessor.class);

	/********************** Member Functions **************************/

	/**
	 * Determines the current schedule adherence for the vehicle. If vehicle at
	 * a stop with a scheduled departure time then the schedule adherence for
	 * that stop is returned. Otherwise will look at when the vehicle is
	 * expected to be at the next stop with a scheduled time and provide the
	 * expected schedule adherence for that stop. Doing it this way is useful
	 * because it allows the schedule adherence to be updated while the vehicle
	 * is in between stops.
	 * 
	 * @param vehicleState
	 * @return The real-time schedule adherence for the vehicle, or null if
	 *         vehicle is not predictable or there are no upcoming stops with a
	 *         schedule time.
	 */
	public static TemporalDifference generate(VehicleState vehicleState) {
		// If vehicle not matched/predictable then cannot provide schedule
		// adherence
		if (!vehicleState.isPredictable())
			return null;
		
		// Convenience variables
		TemporalMatch match = vehicleState.getMatch();		
		Trip trip = match.getTrip();
		Date avlTime = vehicleState.getAvlReport().getDate();
		String vehicleId = vehicleState.getVehicleId();
		
		// If vehicle at a stop with a scheduled departure time then the 
		// schedule adherence is either 0 because the departure time hasn't 
		// been reached yet or the vehicle is late.
		VehicleAtStopInfo stopInfo = match.getAtStop();
		if (stopInfo != null) {
			ScheduleTime schedTime = stopInfo.getScheduleTime();	
			
			if (schedTime != null && schedTime.getDepartureTime() != null) {
				// Determine the scheduled departure time in epoch time
				long departureEpochTime = Core.getInstance().getTime()
						.getEpochTime(schedTime.getDepartureTime(), avlTime);
				
				// Wait stops are handled specially since if before the 
				// departure time then schedule adherence is 0. The scheduled
				// arrival time doesn't matter.
				if (stopInfo.isWaitStop()) {
					// If departure time hasn't been reached yet...
					if (avlTime.getTime() < departureEpochTime) {
						// Departure time not yet reached so perfectly on time!
						logger.debug("For vehicleId={} vehicle at wait stop " +
								"but haven't reached departure time yet so " +
								"returning 0 as the schedule adherence. " +
								"avlTime={} and scheduled departure time={}",
								vehicleId, avlTime, schedTime);
						return new TemporalDifference(0);
					} else {
						TemporalDifference scheduleAdherence = 
								new TemporalDifference(departureEpochTime - 
										avlTime.getTime());
	
						// Already past departure time so return that vehicle 
						// is late
						logger.debug("For vehicleId={} vehicle at wait stop " +
								"but have reached departure time so returning " +
								"schedule adherence={}. avlTime={} and " +
								"scheduled departure time={}",
								vehicleId, scheduleAdherence, avlTime, 
								schedTime);
						return scheduleAdherence;
					}					
				} else { 
					// Not a wait stop where vehicle is supposed to wait
					// to depart until scheduled time. Therefore simply
					// return difference between scheduled departure
					// time and the AVL time.
					TemporalDifference scheduleAdherence = 
							new TemporalDifference(departureEpochTime - 
									avlTime.getTime());

					// Already past departure time so return that vehicle 
					// is late
					logger.debug("For vehicleId={} vehicle at stop but " +
							"have reached departure time so returning " +
							"schedule adherence={}. avlTime={} and " +
							"scheduled time={}",
							vehicleId, scheduleAdherence, avlTime, 
							schedTime);
					return scheduleAdherence;
				}
			}
		}
		
		// Vehicle wasn't at a stop with a schedule time so determine the
		// schedule adherence by looking at when it is expected to arrive
		// at the next stop with a scheduled time. Determine the 
		// appropriate match to use for the upcoming stop where there is a 
		// schedule time.		
		SpatialMatch matchAtStopWithScheduleTime = 
				match.getMatchAtNextStopWithScheduleTime();
		if (matchAtStopWithScheduleTime == null)
			return null;
		
		// Determine how long it is expected to take for vehicle to get to 
		// that stop
		int travelTimeToStopMsec = TravelTimes.getInstance()
				.expectedTravelTimeBetweenMatches(vehicleId, avlTime,
						match, matchAtStopWithScheduleTime);
		
		// If using departure time then add in expected stop wait time
		int stopPathIndex = matchAtStopWithScheduleTime.getStopPathIndex();
		ScheduleTime scheduleTime = trip.getScheduleTime(stopPathIndex);
		if (scheduleTime.getDepartureTime() != null) {
			//TravelTimesForStopPath 
			int stopTime = trip.getTravelTimesForStopPath(stopPathIndex)
					.getStopTimeMsec();
			travelTimeToStopMsec += stopTime;
		}
		
		// Return the schedule adherence
		long expectedTime = avlTime.getTime() + travelTimeToStopMsec;
		long departureEpochTime = Core.getInstance().getTime()
				.getEpochTime(scheduleTime.getTime(), avlTime);
		TemporalDifference scheduleAdherence = 
				new TemporalDifference(departureEpochTime - expectedTime);
		logger.debug("For vehicleId={} vehicle not at stop returning " +
				"schedule adherence={}. avlTime={} and scheduled time={}",
				vehicleId, scheduleAdherence, avlTime, scheduleTime);
		return scheduleAdherence;
	}
	
	/**
	 * We define effective schedule time as where the bus currently falls in the schedule based on 
	 * its current position.
	 */
	public static TemporalDifference generateEffectiveScheduleDifference(VehicleState vehicleState) {
		if (vehicleState == null)
			return null;
		TemporalMatch match = vehicleState.getMatch();
		if (match == null)
			return null;
		Trip trip = match.getTrip();
		if (trip == null)
			return null;

		long avlTime = match.getAvlTime();
		String vehicleId = vehicleState.getVehicleId();

		int nextStopPathIndex = match.getStopPathIndex();
		int previousStopPathIndex = nextStopPathIndex - 1;

		if (previousStopPathIndex < 0) {
			// we are either before the trip or at the first stop (layover)
			Integer firstStopTimeSecs = getScheduledTimeSecs(trip, 0);
			if (firstStopTimeSecs == null) {
				logger.debug("vehicleId {} has no scheduled time at origin stop 0", vehicleId);
				return null;
			}
			Long departureEpoch = Core.getInstance().getTime().getEpochTime(firstStopTimeSecs, avlTime);

			// if trip has not started yet schedule difference = 0,
			// unless previous trip is active in which case schedule difference=early
			long difference = avlTime - departureEpoch;

			if (difference < 0) {
				difference = 0;

				int tripIndex = match.getTripIndex();
				if (tripIndex > 0 && match.getBlock() != null) {
					Trip prevTrip = match.getBlock().getTrip(tripIndex - 1);
					if (prevTrip != null) {
						Long epochEndTime = Core.getInstance().getTime().getEpochTime(prevTrip.getEndTime(), avlTime);

						difference = Math.min(0, avlTime - epochEndTime);

						logger.debug("vehicleId {} has schedDev before trip set by previous trip of {}",
								vehicleId,
								difference);
					}
				}
			}

			logger.debug("vehicleId {} has schedDev before trip start of {}",
					vehicleId,
					difference);

			return new TemporalDifference(difference);
		}

		if (match.isAtStop()) {
			// If at stop, nextStopPathIndex can be for current stop or next stop depending
			// on match.atEndOfPathStop()
			VehicleAtStopInfo atStop = match.getAtStop();
			if (atStop != null && atStop.getTripIndex() == match.getTripIndex()) {
				Integer departureSecs = getScheduledTimeSecs(trip, atStop.getStopPathIndex());
				if (departureSecs != null) {
					Long departureEpoch = Core.getInstance().getTime()
							.getEpochTime(departureSecs, avlTime);
					if (departureEpoch > avlTime) {
						logger.debug("vehicleId {} has schedDev at stop of 0",
								vehicleId);
					}
					logger.debug("vehicleId {} has schedDev at stop of {}",
							vehicleId,
							(avlTime - departureEpoch));
					return new TemporalDifference(avlTime - departureEpoch);
				}
			}
		}

		// Between timed stops (or at an untimed intermediate stop):
		// interpolate effective schedule across the surrounding timed bracket in the current trip.
		int numStopPaths = trip.getNumberStopPaths();
		int fromStopIdx = findPreviousTimedStopIndex(trip, nextStopPathIndex - 1);
		int toStopIdx = findNextTimedStopIndex(trip, nextStopPathIndex, numStopPaths);
		if (fromStopIdx < 0 || toStopIdx < 0) {
			logger.debug("vehicleId {} has no timed bracket around stopPathIndex={} in tripId={}",
					vehicleId, nextStopPathIndex, trip.getId());
			return null;
		}

		double distanceAlongStopPath = match.getDistanceAlongStopPath();
		if (!Double.isFinite(distanceAlongStopPath) || distanceAlongStopPath < 0.0) {
			logger.debug("vehicleId {} has unusable distanceAlongStopPath={} for interpolation",
					vehicleId, distanceAlongStopPath);
			return null;
		}

		double totalDistance = 0.0;
		double traveledDistance = 0.0;
		for (int idx = fromStopIdx + 1; idx <= toStopIdx; idx++) {
			StopPath path = trip.getStopPath(idx);
			if (path == null) {
				logger.debug("vehicleId {} encountered null StopPath at index {} in tripId={}",
						vehicleId, idx, trip.getId());
				return null;
			}
			double pathLength = path.getLength();
			if (!Double.isFinite(pathLength) || pathLength < 0.0) {
				logger.debug("vehicleId {} encountered unusable StopPath length={} at index {}",
						vehicleId, pathLength, idx);
				return null;
			}
			totalDistance += pathLength;
			if (idx < nextStopPathIndex) {
				traveledDistance += pathLength;
			} else if (idx == nextStopPathIndex) {
				traveledDistance += distanceAlongStopPath;
			}
		}

		if (!Double.isFinite(totalDistance) || totalDistance <= 0.0) {
			logger.debug("vehicleId {} has non-positive bracket distance={} for interpolation",
					vehicleId, totalDistance);
			return null;
		}

		double ratio = Math.min(1.0, Math.max(0.0, traveledDistance / totalDistance));
		long fromStopTimeSecs = getScheduledTimeSecs(trip, fromStopIdx);
		long toStopTimeSecs = getScheduledTimeSecs(trip, toStopIdx);
		long pathTime = toStopTimeSecs - fromStopTimeSecs;

		int effectiveStopTimeSec = (int) (fromStopTimeSecs + (pathTime * ratio));
		Long effectiveScheduleTimeEpoch = Core.getInstance().getTime().getEpochTime(effectiveStopTimeSec, avlTime);

		logger.debug("vehicleId {} has interpolated schedDev of {}, avlTime={}, effective={}",
				vehicleId,
				Time.elapsedTimeStr(avlTime - effectiveScheduleTimeEpoch),
				Time.timeStr(avlTime),
				Time.timeStr(effectiveScheduleTimeEpoch));
		return new TemporalDifference(avlTime - effectiveScheduleTimeEpoch);
	}

	private static Integer getScheduledTimeSecs(Trip trip, int stopPathIndex) {
		if (stopPathIndex < 0 || stopPathIndex >= trip.getNumberStopPaths())
			return null;
		ScheduleTime schedTime = trip.getScheduleTime(stopPathIndex);
		return schedTime != null ? schedTime.getTime() : null;
	}

	private static int findPreviousTimedStopIndex(Trip trip, int startIndex) {
		for (int i = Math.min(startIndex, trip.getNumberStopPaths() - 1); i >= 0; i--) {
			if (getScheduledTimeSecs(trip, i) != null)
				return i;
		}
		return -1;
	}

	private static int findNextTimedStopIndex(Trip trip, int startIndex, int numStopPaths) {
		for (int i = Math.max(0, startIndex); i < numStopPaths; i++) {
			if (getScheduledTimeSecs(trip, i) != null)
				return i;
		}
		return -1;
	}
}
