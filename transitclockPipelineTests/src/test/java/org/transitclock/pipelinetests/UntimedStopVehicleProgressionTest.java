package org.transitclock.pipelinetests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;

import org.junit.ClassRule;
import org.junit.Test;
import org.transitclock.core.AvlProcessor;
import org.transitclock.core.RealTimeSchedAdhProcessor;
import org.transitclock.core.TemporalDifference;
import org.transitclock.core.TemporalMatch;
import org.transitclock.core.VehicleState;
import org.transitclock.core.dataCache.PredictionDataCache;
import org.transitclock.core.dataCache.StopArrivalDepartureCacheFactory;
import org.transitclock.core.dataCache.StopArrivalDepartureCacheKey;
import org.transitclock.core.dataCache.VehicleDataCache;
import org.transitclock.core.dataCache.VehicleStateManager;
import org.transitclock.db.structs.AvlReport;
import org.transitclock.db.structs.AvlReport.AssignmentType;
import org.transitclock.db.structs.Location;
import org.transitclock.db.structs.StopPath;
import org.transitclock.db.structs.Trip;
import org.transitclock.db.structs.VectorWithHeading;
import org.transitclock.ipc.data.IpcArrivalDeparture;
import org.transitclock.ipc.data.IpcPrediction;
import org.transitclock.ipc.data.IpcPredictionsForRouteStopDest;
import org.transitclock.ipc.data.IpcVehicleComplete;

/**
 * Real-Core regression test driving a vehicle through a trip whose
 * intermediate stops are untimed (valid timed first and last stops only).
 * Verifies that successive AVL reports approaching, reaching, and leaving
 * untimed intermediate stops continue matching, generating predictions, and
 * recording observed arrival/departure events without inventing scheduled times.
 */
public class UntimedStopVehicleProgressionTest {

	private static final String BLOCK_ID = "SE-08";
	private static final String TRIP_ID = "868588900";
	private static final String ROUTE_SHORT_NAME = "5A";
	private static final Set<String> UNTIMED_INTERMEDIATE_STOPS =
			Set.of("13056", "14078", "15241");

	// 2016-06-20 11:55:00 America/New_York (EDT = UTC-4) -> 15:55:00 UTC.
	private static final long STOP_1_DEPARTURE_EPOCH_MS = 1466438100000L;

	@ClassRule
	public static final CoreHarness CORE = CoreHarness.withWmata5A(
			UntimedStopVehicleProgressionTest::blankIntermediateStopTimesOnTrip);

	private static void blankIntermediateStopTimesOnTrip(Path stagedDir) {
		Path stopTimesPath = stagedDir.resolve("stop_times.txt");
		try {
			List<String> lines = Files.readAllLines(stopTimesPath);
			List<String> updated = new ArrayList<>(lines.size());
			for (int i = 0; i < lines.size(); i++) {
				String line = lines.get(i);
				if (i == 0 || line.isEmpty()) {
					updated.add(line);
					continue;
				}
				String[] parts = line.split(",", -1);
				if (parts.length >= 4
						&& TRIP_ID.equals(parts[0])
						&& UNTIMED_INTERMEDIATE_STOPS.contains(parts[1])) {
					parts[2] = "";
					parts[3] = "";
					updated.add(String.join(",", parts));
				} else {
					updated.add(line);
				}
			}
			Files.write(stopTimesPath, updated);
		} catch (IOException e) {
			throw new UncheckedIOException(
					"Failed to customize staged stop_times.txt for untimed stop test", e);
		}
	}

	private static Location locationAlongStopPath(StopPath path, double fraction) {
		double targetDist = path.getLength() * fraction;
		double traversed = 0.0;
		for (int i = 0; i < path.getNumberSegments(); i++) {
			VectorWithHeading seg = path.getSegmentVector(i);
			double len = seg.length();
			if (traversed + len >= targetDist || i == path.getNumberSegments() - 1) {
				double along = Math.max(0.0, Math.min(len, targetDist - traversed));
				return seg.locAlongVector(along);
			}
			traversed += len;
		}
		return path.getStopLocation();
	}

	private static void sendAvl(String vehicleId, Location loc, long timeMs) {
		CORE.setNow(timeMs);
		AvlReport report = new AvlReport(vehicleId, timeMs, loc.getLat(), loc.getLon(),
				Float.NaN, Float.NaN, "test");
		report.setAssignment(BLOCK_ID, AssignmentType.BLOCK_ID);
		AvlProcessor.getInstance().processAvlReport(report);
	}

	@Test
	public void vehicleProgressesAcrossUntimedIntermediateStopsWithPredictionsAndArrDep() {
		Trip trip = CORE.dbConfig().getTrip(TRIP_ID);
		assertThat(trip).isNotNull();
		assertThat(trip.getScheduleTime(0)).isNotNull();
		assertThat(trip.getScheduleTime(1)).isNull();
		assertThat(trip.getScheduleTime(2)).isNull();
		assertThat(trip.getScheduleTime(3)).isNull();
		assertThat(trip.getScheduleTime(4)).isNotNull();

		String vehicleId = "v-untimed-prog";
		Location atStop0 = trip.getStopPath(0).getStopLocation();
		Location approachingStop1 = locationAlongStopPath(trip.getStopPath(1), 0.5);
		Location atStop1 = trip.getStopPath(1).getStopLocation();
		Location leavingStop1 = locationAlongStopPath(trip.getStopPath(2), 0.15);
		Location atStop2 = trip.getStopPath(2).getStopLocation();

		long[] times = {
				STOP_1_DEPARTURE_EPOCH_MS,
				STOP_1_DEPARTURE_EPOCH_MS + 4L * 60_000L,
				STOP_1_DEPARTURE_EPOCH_MS + 8L * 60_000L,
				STOP_1_DEPARTURE_EPOCH_MS + 12L * 60_000L,
				STOP_1_DEPARTURE_EPOCH_MS + 35L * 60_000L
		};
		Location[] locations = {
				atStop0, approachingStop1, atStop1, leavingStop1, atStop2
		};

		List<Integer> observedIndices = new ArrayList<>();
		for (int i = 0; i < times.length; i++) {
			sendAvl(vehicleId, locations[i], times[i]);

			VehicleState state = VehicleStateManager.getInstance().getVehicleState(vehicleId);
			assertThat(state.isPredictable())
					.as("vehicle should remain predictable at report %s", i)
					.isTrue();
			assertThat(state.getAvlReport().getTime())
					.as("state AVL report timestamp should match report %s", i)
					.isEqualTo(times[i]);
			TemporalMatch match = state.getMatch();
			assertThat(match).isNotNull();
			assertThat(match.getAvlTime())
					.as("match AVL timestamp should match report %s", i)
					.isEqualTo(times[i]);
			assertThat(match.getTrip().getId()).isEqualTo(TRIP_ID);
			observedIndices.add(match.getStopPathIndex());

			TemporalDifference effDiff =
					RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(state);
			assertThat(effDiff)
					.as("effective schedule difference should be computable at report %s", i)
					.isNotNull();

			final int reportIndex = i;
			final long reportTime = times[i];
			List<IpcPrediction> preds = state.getPredictions();
			assertThat(preds)
					.as("predictions should be generated at report %s", reportIndex)
					.isNotEmpty()
					.allSatisfy(p -> assertThat(p.getAvlTime())
							.as("prediction AVL timestamp should match report %s", reportIndex)
							.isEqualTo(reportTime));

			IpcVehicleComplete publishedVehicle = VehicleDataCache.getInstance().getVehicle(vehicleId);
			assertThat(publishedVehicle)
					.as("published vehicle snapshot should exist at report %s", i)
					.isNotNull();
			assertThat(publishedVehicle.getAvl().getTime())
					.as("published vehicle snapshot AVL timestamp should match report %s", i)
					.isEqualTo(times[i]);
		}

		// Monotonic progression from stop 0 through untimed stops 1 and 2.
		assertThat(observedIndices.get(0)).isEqualTo(0);
		assertThat(observedIndices.get(1)).isEqualTo(1);
		assertThat(observedIndices.get(2)).isGreaterThanOrEqualTo(1);
		assertThat(observedIndices.get(4)).isGreaterThanOrEqualTo(2);
		for (int i = 1; i < observedIndices.size(); i++) {
			assertThat(observedIndices.get(i)).isGreaterThanOrEqualTo(observedIndices.get(i - 1));
		}

		// Fresh published predictions exist in PredictionDataCache for the downstream timed stop.
		long latestAvlTime = times[times.length - 1];
		List<IpcPredictionsForRouteStopDest> cachedForLastStop =
				PredictionDataCache.getInstance().getPredictions(
						ROUTE_SHORT_NAME, null, "17201");
		List<IpcPrediction> cachedForVehicle = cachedForLastStop.stream()
				.flatMap(p -> p.getPredictionsForRouteStop().stream())
				.filter(p -> vehicleId.equals(p.getVehicleId()))
				.toList();
		assertThat(cachedForVehicle)
				.as("PredictionDataCache should have predictions for %s at stop 17201", vehicleId)
				.isNotEmpty()
				.allSatisfy(p -> assertThat(p.getAvlTime())
						.as("cached predictions should carry the latest AVL timestamp")
						.isEqualTo(latestAvlTime));

		// Observed arrival/departure records accumulated for visited stops including untimed stop 13056.
		List<IpcArrivalDeparture> stop1History =
				StopArrivalDepartureCacheFactory.getInstance().getStopHistory(
						new StopArrivalDepartureCacheKey("13056", new Date(times[4])));
		long vehicleAdAtUntimedStop = stop1History == null ? 0 : stop1History.stream()
				.filter(e -> vehicleId.equals(e.getVehicleId()))
				.count();
		assertThat(vehicleAdAtUntimedStop)
				.as("observed arrival/departure should be recorded at untimed stop 13056")
				.isGreaterThanOrEqualTo(1);

		// Untimed intermediate stops must still have null ScheduleTime (not invented).
		assertThat(trip.getScheduleTime(1)).isNull();
		assertThat(trip.getScheduleTime(2)).isNull();
		assertThat(trip.getScheduleTime(3)).isNull();
	}
}
