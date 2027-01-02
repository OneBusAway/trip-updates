package org.transitclock.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.Test;
import org.mockito.MockedStatic;
import org.transitclock.applications.Core;
import org.transitclock.db.structs.Block;
import org.transitclock.db.structs.Location;
import org.transitclock.db.structs.ScheduleTime;
import org.transitclock.db.structs.StopPath;
import org.transitclock.db.structs.Trip;
import org.transitclock.db.structs.TripPattern;
import org.transitclock.db.structs.VectorWithHeading;
import org.transitclock.utils.Time;

public class EffectiveScheduleDifferenceTest {

	// 2023-11-14 08:00:00 UTC
	private static final long BASE_EPOCH_MS = 1_700_000_000_000L;
	private static final int BASE_SECS = 28800; // 08:00:00

	private static Block buildBlockWithLengthsAndTimes(
			double[] pathLengths, ScheduleTime[] scheduleTimes) {
		Block block = mock(Block.class);
		Trip trip = mock(Trip.class);
		TripPattern tripPattern = mock(TripPattern.class);
		List<StopPath> stopPaths = new ArrayList<>();

		for (int i = 0; i < scheduleTimes.length; i++) {
			double len = pathLengths[i];
			VectorWithHeading seg = mock(VectorWithHeading.class);
			when(seg.length()).thenReturn(len);
			when(seg.locAlongVector(org.mockito.ArgumentMatchers.anyDouble()))
					.thenReturn(new Location(0.0, 0.0));

			StopPath sp = mock(StopPath.class);
			when(sp.getNumberSegments()).thenReturn(1);
			when(sp.getSegmentVector(0)).thenReturn(seg);
			when(sp.getSegmentVectors()).thenReturn(Collections.singletonList(seg));
			when(sp.getLength()).thenReturn(len);
			when(sp.getBeforeStopDistance()).thenReturn(20.0);
			when(sp.getAfterStopDistance()).thenReturn(20.0);
			when(sp.isLayoverStop()).thenReturn(false);
			when(sp.getStopId()).thenReturn("stop-" + i);
			when(sp.getGtfsStopSeq()).thenReturn(i);
			stopPaths.add(sp);

			when(block.getStopPath(0, i)).thenReturn(sp);
			when(block.isLayover(0, i)).thenReturn(false);
			when(block.isWaitStop(0, i)).thenReturn(false);
			when(block.numSegments(0, i)).thenReturn(1);
			when(block.getSegmentVector(0, i, 0)).thenReturn(seg);
			when(block.getScheduleTime(0, i)).thenReturn(scheduleTimes[i]);
			when(trip.getStopPath(i)).thenReturn(sp);
			when(trip.getScheduleTime(i)).thenReturn(scheduleTimes[i]);
			when(tripPattern.getStopPath(i)).thenReturn(sp);
		}

		when(tripPattern.getStopPaths()).thenReturn(stopPaths);
		when(trip.getTripPattern()).thenReturn(tripPattern);
		when(trip.getBlock()).thenReturn(block);
		when(trip.getNumberStopPaths()).thenReturn(scheduleTimes.length);
		when(block.getTrips()).thenReturn(Collections.singletonList(trip));
		when(block.getTrip(0)).thenReturn(trip);
		when(block.numTrips()).thenReturn(1);
		when(block.numStopPaths(0)).thenReturn(scheduleTimes.length);
		when(block.isNoSchedule()).thenReturn(false);
		when(block.getId()).thenReturn("block-1");
		return block;
	}

	private static VehicleState vehicleStateAt(
			Block block, int stopPathIndex, double distanceAlongSegment, long avlTimeMs) {
		SpatialMatch spatialMatch = new SpatialMatch(
				avlTimeMs, block, 0, stopPathIndex, 0, 0.0, distanceAlongSegment);
		TemporalMatch match = new TemporalMatch(spatialMatch, new TemporalDifference(0));
		VehicleState vs = mock(VehicleState.class);
		when(vs.isPredictable()).thenReturn(true);
		when(vs.getVehicleId()).thenReturn("veh-1");
		when(vs.getMatch()).thenReturn(match);
		return vs;
	}

	private static MockedStatic<Core> stubCoreTimeFromBase() {
		Time time = mock(Time.class);
		when(time.getEpochTime(org.mockito.ArgumentMatchers.anyInt(), anyLong()))
				.thenAnswer(inv -> {
					int secs = inv.getArgument(0);
					return BASE_EPOCH_MS + (secs - BASE_SECS) * 1000L;
				});
		Core core = mock(Core.class);
		when(core.getTime()).thenReturn(time);

		MockedStatic<Core> coreMock = mockStatic(Core.class);
		coreMock.when(Core::getInstance).thenReturn(core);
		return coreMock;
	}

	@Test
	public void betweenStops_unequalPathLengths_interpolatesByCumulativeDistance() {
		// Timed bracket: stop 0 (28800s) -> stop 3 (29600s), total 800s.
		// Path lengths from stop 0 to stop 3: 100m + 300m + 400m = 800m (1s/m).
		// Equal stop-index average at (stopPathIndex=2, dist=100) would be
		// (1 + 100/300) / 3 * 800 = 355.5s (29155s), whereas cumulative distance
		// is (100 + 100) / 800 * 800 = 200s (29000s).
		double[] lengths = { 50.0, 100.0, 300.0, 400.0 };
		ScheduleTime[] times = {
				new ScheduleTime(BASE_SECS, BASE_SECS),
				null,
				new ScheduleTime(null, null),
				new ScheduleTime(BASE_SECS + 800, null)
		};
		Block block = buildBlockWithLengthsAndTimes(lengths, times);

		// Vehicle is 200m into the 800m bracket -> effective time = BASE_SECS + 200.
		// Set AVL time 30s later -> +30_000 ms (positive = late).
		long avlTime = BASE_EPOCH_MS + 230_000L;
		VehicleState vs = vehicleStateAt(block, 2, 100.0, avlTime);

		try (MockedStatic<Core> coreMock = stubCoreTimeFromBase()) {
			TemporalDifference diff =
					RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vs);

			assertThat(diff).isNotNull();
			assertThat(diff.getTemporalDifference()).isEqualTo(30_000);
		}
	}

	@Test
	public void atUntimedStop_bothEndOfPathAndBeginningOfPath_interpolateAcrossBracket() {
		double[] lengths = { 50.0, 100.0, 300.0, 400.0 };
		ScheduleTime[] times = {
				new ScheduleTime(BASE_SECS, BASE_SECS),
				null,
				new ScheduleTime(null, null),
				new ScheduleTime(BASE_SECS + 800, null)
		};
		Block block = buildBlockWithLengthsAndTimes(lengths, times);

		try (MockedStatic<Core> coreMock = stubCoreTimeFromBase()) {
			// atEndOfPathStop on untimed stop 1 (90m into 100m path, within 20m beforeStopDistance).
			long avlEnd = BASE_EPOCH_MS + 90_000L + 15_000L; // 15s late
			VehicleState vsEnd = vehicleStateAt(block, 1, 90.0, avlEnd);
			assertThat(vsEnd.getMatch().atEndOfPathStop()).isTrue();

			TemporalDifference diffEnd =
					RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vsEnd);
			assertThat(diffEnd).isNotNull();
			assertThat(diffEnd.getTemporalDifference()).isEqualTo(15_000);

			// atBeginningOfPathStop on path 2 (10m past untimed stop 1, within 20m afterStopDistance).
			// Cumulative distance = 100 + 10 = 110m -> effective time = BASE_SECS + 110.
			long avlBeg = BASE_EPOCH_MS + 110_000L - 10_000L; // 10s early -> negative
			VehicleState vsBeg = vehicleStateAt(block, 2, 10.0, avlBeg);
			assertThat(vsBeg.getMatch().atBeginningOfPathStop()).isTrue();

			TemporalDifference diffBeg =
					RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vsBeg);
			assertThat(diffBeg).isNotNull();
			assertThat(diffBeg.getTemporalDifference()).isEqualTo(-10_000);
		}
	}

	@Test
	public void atTimedStop_usesTimedStopDirectly() {
		double[] lengths = { 50.0, 100.0, 300.0, 400.0 };
		ScheduleTime[] times = {
				new ScheduleTime(BASE_SECS, BASE_SECS),
				null,
				new ScheduleTime(null, null),
				new ScheduleTime(BASE_SECS + 800, null)
		};
		Block block = buildBlockWithLengthsAndTimes(lengths, times);

		// Vehicle is at timed stop 3 (390m into 400m path, within 20m beforeStopDistance).
		// Uses stop 3's scheduled time (BASE_SECS + 800) directly, not interpolated 790s.
		long avlTime = BASE_EPOCH_MS + 800_000L + 25_000L;
		VehicleState vs = vehicleStateAt(block, 3, 390.0, avlTime);
		assertThat(vs.getMatch().atEndOfPathStop()).isTrue();

		try (MockedStatic<Core> coreMock = stubCoreTimeFromBase()) {
			TemporalDifference diff =
					RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vs);

			assertThat(diff).isNotNull();
			assertThat(diff.getTemporalDifference()).isEqualTo(25_000);
		}
	}

	@Test
	public void fullyTimed_arrivalOnly_departureOnly_andMidnightZeroArePreserved() {
		// Stop 0: midnight 0s (departure-only)
		// Stop 1: 600s (arrival-only)
		// Stop 2: 1200s (both)
		double[] lengths = { 50.0, 200.0, 200.0 };
		ScheduleTime[] times = {
				new ScheduleTime(null, 0),
				new ScheduleTime(600, null),
				new ScheduleTime(1200, 1200)
		};
		Block block = buildBlockWithLengthsAndTimes(lengths, times);

		Time time = mock(Time.class);
		when(time.getEpochTime(org.mockito.ArgumentMatchers.anyInt(), anyLong()))
				.thenAnswer(inv -> {
					int secs = inv.getArgument(0);
					return BASE_EPOCH_MS + secs * 1000L;
				});
		Core core = mock(Core.class);
		when(core.getTime()).thenReturn(time);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			coreMock.when(Core::getInstance).thenReturn(core);

			// Midpoint between midnight (0s) and arrival-only (600s) -> effective 300s.
			VehicleState vsMid1 = vehicleStateAt(block, 1, 100.0, BASE_EPOCH_MS + 320_000L);
			TemporalDifference diff1 =
					RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vsMid1);
			assertThat(diff1).isNotNull();
			assertThat(diff1.getTemporalDifference()).isEqualTo(20_000);

			// Midpoint between arrival-only (600s) and fully timed (1200s) -> effective 900s.
			VehicleState vsMid2 = vehicleStateAt(block, 2, 100.0, BASE_EPOCH_MS + 890_000L);
			TemporalDifference diff2 =
					RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vsMid2);
			assertThat(diff2).isNotNull();
			assertThat(diff2.getTemporalDifference()).isEqualTo(-10_000);
		}
	}

	@Test
	public void originStopZero_preservesPositiveDelayAndPreviousTripEarlyHandling() {
		double[] lengths = { 50.0, 200.0 };
		ScheduleTime[] times = {
				new ScheduleTime(BASE_SECS, BASE_SECS),
				new ScheduleTime(BASE_SECS + 300, null)
		};
		Block block = buildBlockWithLengthsAndTimes(lengths, times);
		Trip trip0 = block.getTrip(0);
		when(trip0.getEndTime()).thenReturn(BASE_SECS - 120);

		try (MockedStatic<Core> coreMock = stubCoreTimeFromBase()) {
			// After departure at stop 0 -> positive difference
			VehicleState afterDep = vehicleStateAt(block, 0, 25.0, BASE_EPOCH_MS + 45_000L);
			TemporalDifference diffLate =
					RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(afterDep);
			assertThat(diffLate).isNotNull();
			assertThat(diffLate.getTemporalDifference()).isEqualTo(45_000);

			// Before departure at stop 0 on tripIndex 0 -> clamped to 0
			VehicleState beforeDep = vehicleStateAt(block, 0, 25.0, BASE_EPOCH_MS - 60_000L);
			TemporalDifference diffEarly =
					RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(beforeDep);
			assertThat(diffEarly).isNotNull();
			assertThat(diffEarly.getTemporalDifference()).isEqualTo(0);

			// Before departure at stop 0 on tripIndex 1 with prevTrip ending at BASE_SECS - 120
			// and AVL at BASE_SECS - 180 -> -60_000 ms
			Trip trip1 = block.getTrips().get(0);
			when(block.getTrips()).thenReturn(java.util.Arrays.asList(trip0, trip1));
			when(block.numTrips()).thenReturn(2);
			when(block.getTrip(1)).thenReturn(trip1);
			when(block.numStopPaths(1)).thenReturn(2);
			for (int i = 0; i < 2; i++) {
				StopPath sp = trip1.getStopPath(i);
				VectorWithHeading seg = sp.getSegmentVector(0);
				when(block.getStopPath(1, i)).thenReturn(sp);
				when(block.isLayover(1, i)).thenReturn(false);
				when(block.isWaitStop(1, i)).thenReturn(false);
				when(block.numSegments(1, i)).thenReturn(1);
				when(block.getSegmentVector(1, i, 0)).thenReturn(seg);
				when(block.getScheduleTime(1, i)).thenReturn(times[i]);
			}
			SpatialMatch smTrip1 = new SpatialMatch(
					BASE_EPOCH_MS - 180_000L, block, 1, 0, 0, 0.0, 25.0);
			VehicleState vsTrip1 = mock(VehicleState.class);
			when(vsTrip1.isPredictable()).thenReturn(true);
			when(vsTrip1.getVehicleId()).thenReturn("veh-1");
			when(vsTrip1.getMatch()).thenReturn(
					new TemporalMatch(smTrip1, new TemporalDifference(0)));

			TemporalDifference diffPrevTrip =
					RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vsTrip1);
			assertThat(diffPrevTrip).isNotNull();
			assertThat(diffPrevTrip.getTemporalDifference()).isEqualTo(-60_000);
		}
	}

	@Test
	public void unavailableAnchors_returnsNullInsteadOfZeroOrCrossingTrips() {
		// No later timed stop in current trip
		double[] lengths = { 50.0, 200.0, 200.0 };
		ScheduleTime[] noLaterTimes = {
				new ScheduleTime(BASE_SECS, BASE_SECS),
				null,
				new ScheduleTime(null, null)
		};
		Block noLaterBlock = buildBlockWithLengthsAndTimes(lengths, noLaterTimes);
		VehicleState vsNoLater = vehicleStateAt(noLaterBlock, 1, 100.0, BASE_EPOCH_MS + 10_000L);

		// No earlier timed stop in current trip
		ScheduleTime[] noEarlierTimes = {
				null,
				new ScheduleTime(null, null),
				new ScheduleTime(BASE_SECS + 600, null)
		};
		Block noEarlierBlock = buildBlockWithLengthsAndTimes(lengths, noEarlierTimes);
		VehicleState vsNoEarlier = vehicleStateAt(noEarlierBlock, 1, 100.0, BASE_EPOCH_MS + 10_000L);
		VehicleState vsOriginUntimed = vehicleStateAt(noEarlierBlock, 0, 25.0, BASE_EPOCH_MS + 10_000L);

		try (MockedStatic<Core> coreMock = stubCoreTimeFromBase()) {
			assertThat(RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vsNoLater))
					.isNull();
			assertThat(RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vsNoEarlier))
					.isNull();
			assertThat(RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vsOriginUntimed))
					.isNull();
		}
	}

	@Test
	public void unusableGeometry_returnsNullSafely() {
		// Zero-length bracket
		double[] zeroLengths = { 50.0, 0.0, 0.0 };
		ScheduleTime[] times = {
				new ScheduleTime(BASE_SECS, BASE_SECS),
				null,
				new ScheduleTime(BASE_SECS + 600, null)
		};
		Block zeroLenBlock = buildBlockWithLengthsAndTimes(zeroLengths, times);
		VehicleState vsZeroLen = vehicleStateAt(zeroLenBlock, 1, 0.0, BASE_EPOCH_MS + 10_000L);

		// NaN distanceAlongStopPath
		double[] validLengths = { 50.0, 200.0, 200.0 };
		Block validBlock = buildBlockWithLengthsAndTimes(validLengths, times);
		VehicleState vsNaN = vehicleStateAt(validBlock, 1, Double.NaN, BASE_EPOCH_MS + 10_000L);

		// Null VehicleState / null match
		VehicleState vsNullMatch = mock(VehicleState.class);
		when(vsNullMatch.getMatch()).thenReturn(null);

		try (MockedStatic<Core> coreMock = stubCoreTimeFromBase()) {
			assertThat(RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vsZeroLen))
					.isNull();
			assertThat(RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vsNaN))
					.isNull();
			assertThat(RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(null))
					.isNull();
			assertThat(RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vsNullMatch))
					.isNull();
		}
	}

	@Test
	public void fullyTimed_fractionalMidpoint_preservesTruncatingSecondsConversion() {
		double[] lengths = { 50.0, 200.0 };
		ScheduleTime[] times = {
				new ScheduleTime(BASE_SECS, BASE_SECS),
				new ScheduleTime(BASE_SECS + 61, null)
		};
		Block block = buildBlockWithLengthsAndTimes(lengths, times);

		// Halfway along 200m path (100m, outside 20m at-stop thresholds):
		// 28800 + 61 * 0.5 = 28830.5 -> truncated to 28830s (+30s from BASE_SECS).
		// AVL at BASE_EPOCH_MS + 31_000 -> +1000 ms.
		VehicleState vs = vehicleStateAt(block, 1, 100.0, BASE_EPOCH_MS + 31_000L);
		assertThat(vs.getMatch().isAtStop()).isFalse();

		try (MockedStatic<Core> coreMock = stubCoreTimeFromBase()) {
			TemporalDifference diff =
					RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(vs);

			assertThat(diff).isNotNull();
			assertThat(diff.getTemporalDifference()).isEqualTo(1_000);
		}
	}
}
