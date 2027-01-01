package org.transitclock.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.junit.Test;
import org.mockito.MockedStatic;
import org.transitclock.applications.Core;
import org.transitclock.db.structs.AvlReport;
import org.transitclock.db.structs.Block;
import org.transitclock.db.structs.Location;
import org.transitclock.db.structs.ScheduleTime;
import org.transitclock.db.structs.StopPath;
import org.transitclock.db.structs.TravelTimesForStopPath;
import org.transitclock.db.structs.Trip;
import org.transitclock.db.structs.TripPattern;
import org.transitclock.db.structs.VectorWithHeading;
import org.transitclock.utils.Time;

public class RealTimeSchedAdhProcessorTest {

	private static final long AVL_EPOCH = 1_700_000_000_000L;

	@Test
	public void generate_returnsNullWhenNotPredictable() {
		VehicleState vs = mock(VehicleState.class);
		when(vs.isPredictable()).thenReturn(false);

		assertThat(RealTimeSchedAdhProcessor.generate(vs)).isNull();
	}

	@Test
	public void generate_atWaitStopBeforeDepartureReturnsZero() {
		long departureEpoch = AVL_EPOCH + 60_000L;
		VehicleState vs = predictableState();
		VehicleAtStopInfo stopInfo = waitStopWithDeparture(43200);
		when(vs.getMatch().getAtStop()).thenReturn(stopInfo);

		try (MockedStatic<Core> coreMock = stubCoreWithEpochTime(43200, departureEpoch)) {
			TemporalDifference result = RealTimeSchedAdhProcessor.generate(vs);

			assertThat(result).isNotNull();
			assertThat(result.getTemporalDifference()).isEqualTo(0);
		}
	}

	@Test
	public void generate_atWaitStopAfterDepartureReturnsLateness() {
		long departureEpoch = AVL_EPOCH - 30_000L;
		VehicleState vs = predictableState();
		VehicleAtStopInfo stopInfo = waitStopWithDeparture(43200);
		when(vs.getMatch().getAtStop()).thenReturn(stopInfo);

		try (MockedStatic<Core> coreMock = stubCoreWithEpochTime(43200, departureEpoch)) {
			TemporalDifference result = RealTimeSchedAdhProcessor.generate(vs);

			assertThat(result).isNotNull();
			assertThat(result.getTemporalDifference())
					.isEqualTo((int) (departureEpoch - AVL_EPOCH));
		}
	}

	@Test
	public void generate_atRegularStopWithDepartureReturnsDifference() {
		long departureEpoch = AVL_EPOCH + 45_000L;
		VehicleState vs = predictableState();
		VehicleAtStopInfo stopInfo = mock(VehicleAtStopInfo.class);
		ScheduleTime schedTime = new ScheduleTime(null, 43200);
		when(stopInfo.getScheduleTime()).thenReturn(schedTime);
		when(stopInfo.isWaitStop()).thenReturn(false);
		when(vs.getMatch().getAtStop()).thenReturn(stopInfo);

		try (MockedStatic<Core> coreMock = stubCoreWithEpochTime(43200, departureEpoch)) {
			TemporalDifference result = RealTimeSchedAdhProcessor.generate(vs);

			assertThat(result).isNotNull();
			assertThat(result.getTemporalDifference())
					.isEqualTo((int) (departureEpoch - AVL_EPOCH));
		}
	}

	@Test
	public void generate_notAtStopAndNoUpcomingScheduledStopReturnsNull() {
		VehicleState vs = predictableState();
		when(vs.getMatch().getAtStop()).thenReturn(null);
		when(vs.getMatch().getMatchAtNextStopWithScheduleTime()).thenReturn(null);

		assertThat(RealTimeSchedAdhProcessor.generate(vs)).isNull();
	}

	@Test
	public void generate_atStopButScheduleTimeNullFallsThroughToUpcomingStop() {
		// When a stopInfo exists but has no ScheduleTime, the method must
		// fall through to the "look at next stop with schedule time" branch.
		VehicleState vs = predictableState();
		VehicleAtStopInfo stopInfo = mock(VehicleAtStopInfo.class);
		when(stopInfo.getScheduleTime()).thenReturn(null);
		when(vs.getMatch().getAtStop()).thenReturn(stopInfo);
		when(vs.getMatch().getMatchAtNextStopWithScheduleTime()).thenReturn(null);

		assertThat(RealTimeSchedAdhProcessor.generate(vs)).isNull();
	}

	@Test
	public void generate_reachesLaterTimedStopThroughRealLookupAcrossUntimedStops() {
		ScheduleTime[] times = new ScheduleTime[] {
				new ScheduleTime(28800, 28800),
				null,
				new ScheduleTime(null, null),
				new ScheduleTime(29700, 29760)
		};
		Block block = mock(Block.class);
		Trip trip = mock(Trip.class);
		TripPattern tripPattern = mock(TripPattern.class);
		VectorWithHeading segment = new VectorWithHeading(
				new Location(0.0, 0.0), new Location(0.0, 0.002));
		double segLen = segment.length();

		List<StopPath> stopPaths = new ArrayList<>();
		for (int i = 0; i < times.length; i++) {
			StopPath sp = mock(StopPath.class);
			when(sp.getNumberSegments()).thenReturn(1);
			when(sp.getSegmentVector(0)).thenReturn(segment);
			when(sp.getSegmentVectors()).thenReturn(Collections.singletonList(segment));
			when(sp.getLength()).thenReturn(segLen);
			when(sp.getBeforeStopDistance()).thenReturn(50.0);
			when(sp.getAfterStopDistance()).thenReturn(50.0);
			when(sp.isLayoverStop()).thenReturn(false);
			when(sp.getStopId()).thenReturn("stop-" + i);
			when(sp.getGtfsStopSeq()).thenReturn(i);
			stopPaths.add(sp);

			when(block.getStopPath(0, i)).thenReturn(sp);
			when(block.isLayover(0, i)).thenReturn(false);
			when(block.isWaitStop(0, i)).thenReturn(false);
			when(block.numSegments(0, i)).thenReturn(1);
			when(block.getSegmentVector(0, i, 0)).thenReturn(segment);
			when(block.getScheduleTime(0, i)).thenReturn(times[i]);
			when(trip.getStopPath(i)).thenReturn(sp);
			when(trip.getScheduleTime(i)).thenReturn(times[i]);
			when(tripPattern.getStopPath(i)).thenReturn(sp);
		}
		when(tripPattern.getStopPaths()).thenReturn(stopPaths);
		when(trip.getTripPattern()).thenReturn(tripPattern);
		when(trip.getBlock()).thenReturn(block);
		when(trip.getNumberStopPaths()).thenReturn(times.length);
		TravelTimesForStopPath ttForStop3 = mock(TravelTimesForStopPath.class);
		when(ttForStop3.getStopTimeMsec()).thenReturn(10_000);
		when(trip.getTravelTimesForStopPath(3)).thenReturn(ttForStop3);

		when(block.getTrips()).thenReturn(Collections.singletonList(trip));
		when(block.getTrip(0)).thenReturn(trip);
		when(block.numTrips()).thenReturn(1);
		when(block.numStopPaths(0)).thenReturn(times.length);
		when(block.isNoSchedule()).thenReturn(false);
		when(block.getId()).thenReturn("block-1");

		// Midpoint of untimed stopPath 1 (not at stop), so generate() uses
		// real SpatialMatch.getMatchAtNextStopWithScheduleTime() to reach stop 3.
		SpatialMatch spatialMatch = new SpatialMatch(
				AVL_EPOCH, block, 0, 1, 0, 0.0, segLen / 2.0);
		TemporalMatch match = new TemporalMatch(spatialMatch, new TemporalDifference(0));

		VehicleState vs = mock(VehicleState.class);
		when(vs.isPredictable()).thenReturn(true);
		when(vs.getVehicleId()).thenReturn("veh-1");
		AvlReport avl = mock(AvlReport.class);
		when(avl.getDate()).thenReturn(new Date(AVL_EPOCH));
		when(vs.getAvlReport()).thenReturn(avl);
		when(vs.getMatch()).thenReturn(match);

		long departureEpoch = AVL_EPOCH + 150_000L;
		TravelTimes travelTimes = mock(TravelTimes.class);
		when(travelTimes.expectedTravelTimeBetweenMatches(
				eq("veh-1"), any(Date.class), eq(match), any(SpatialMatch.class)))
				.thenReturn(120_000);

		try (MockedStatic<Core> coreMock = stubCoreWithEpochTime(29760, departureEpoch);
				MockedStatic<TravelTimes> ttMock = mockStatic(TravelTimes.class)) {
			ttMock.when(TravelTimes::getInstance).thenReturn(travelTimes);

			TemporalDifference result = RealTimeSchedAdhProcessor.generate(vs);

			// expectedTime = AVL_EPOCH + 120_000 + 10_000 = AVL_EPOCH + 130_000
			// adherence = departureEpoch - expectedTime = 20_000 ms early
			assertThat(result).isNotNull();
			assertThat(result.getTemporalDifference()).isEqualTo(20_000);
		}
	}

	@Test
	public void generate_returnsNullWhenOnlyUntimedStopsRemainThroughRealLookup() {
		ScheduleTime[] times = new ScheduleTime[] {
				new ScheduleTime(28800, 28800),
				null,
				new ScheduleTime(null, null)
		};
		Block block = mock(Block.class);
		Trip trip = mock(Trip.class);
		TripPattern tripPattern = mock(TripPattern.class);
		VectorWithHeading segment = new VectorWithHeading(
				new Location(0.0, 0.0), new Location(0.0, 0.002));
		double segLen = segment.length();

		List<StopPath> stopPaths = new ArrayList<>();
		for (int i = 0; i < times.length; i++) {
			StopPath sp = mock(StopPath.class);
			when(sp.getNumberSegments()).thenReturn(1);
			when(sp.getSegmentVector(0)).thenReturn(segment);
			when(sp.getSegmentVectors()).thenReturn(Collections.singletonList(segment));
			when(sp.getLength()).thenReturn(segLen);
			when(sp.getBeforeStopDistance()).thenReturn(50.0);
			when(sp.getAfterStopDistance()).thenReturn(50.0);
			when(sp.isLayoverStop()).thenReturn(false);
			stopPaths.add(sp);

			when(block.getStopPath(0, i)).thenReturn(sp);
			when(block.isLayover(0, i)).thenReturn(false);
			when(block.isWaitStop(0, i)).thenReturn(false);
			when(block.numSegments(0, i)).thenReturn(1);
			when(block.getSegmentVector(0, i, 0)).thenReturn(segment);
			when(block.getScheduleTime(0, i)).thenReturn(times[i]);
			when(trip.getStopPath(i)).thenReturn(sp);
			when(trip.getScheduleTime(i)).thenReturn(times[i]);
			when(tripPattern.getStopPath(i)).thenReturn(sp);
		}
		when(tripPattern.getStopPaths()).thenReturn(stopPaths);
		when(trip.getTripPattern()).thenReturn(tripPattern);
		when(trip.getBlock()).thenReturn(block);
		when(trip.getNumberStopPaths()).thenReturn(times.length);
		when(block.getTrips()).thenReturn(Collections.singletonList(trip));
		when(block.getTrip(0)).thenReturn(trip);
		when(block.numTrips()).thenReturn(1);
		when(block.numStopPaths(0)).thenReturn(times.length);
		when(block.isNoSchedule()).thenReturn(false);
		when(block.getId()).thenReturn("block-1");

		SpatialMatch spatialMatch = new SpatialMatch(
				AVL_EPOCH, block, 0, 1, 0, 0.0, segLen / 2.0);
		TemporalMatch match = new TemporalMatch(spatialMatch, new TemporalDifference(0));

		VehicleState vs = mock(VehicleState.class);
		when(vs.isPredictable()).thenReturn(true);
		when(vs.getVehicleId()).thenReturn("veh-1");
		AvlReport avl = mock(AvlReport.class);
		when(avl.getDate()).thenReturn(new Date(AVL_EPOCH));
		when(vs.getAvlReport()).thenReturn(avl);
		when(vs.getMatch()).thenReturn(match);

		assertThat(RealTimeSchedAdhProcessor.generate(vs)).isNull();
	}

	private VehicleState predictableState() {
		VehicleState vs = mock(VehicleState.class);
		when(vs.isPredictable()).thenReturn(true);
		when(vs.getVehicleId()).thenReturn("veh-1");

		AvlReport avl = mock(AvlReport.class);
		when(avl.getDate()).thenReturn(new Date(AVL_EPOCH));
		when(vs.getAvlReport()).thenReturn(avl);

		TemporalMatch match = mock(TemporalMatch.class);
		Trip trip = mock(Trip.class);
		when(match.getTrip()).thenReturn(trip);
		when(vs.getMatch()).thenReturn(match);
		return vs;
	}

	private static VehicleAtStopInfo waitStopWithDeparture(int scheduledDeparture) {
		VehicleAtStopInfo stopInfo = mock(VehicleAtStopInfo.class);
		when(stopInfo.getScheduleTime()).thenReturn(new ScheduleTime(null, scheduledDeparture));
		when(stopInfo.isWaitStop()).thenReturn(true);
		return stopInfo;
	}

	private static MockedStatic<Core> stubCoreWithEpochTime(int scheduledSecs,
			long returnedEpoch) {
		Time time = mock(Time.class);
		when(time.getEpochTime(eq(scheduledSecs), any(Date.class))).thenReturn(returnedEpoch);

		Core core = mock(Core.class);
		when(core.getTime()).thenReturn(time);

		MockedStatic<Core> coreMock = mockStatic(Core.class);
		coreMock.when(Core::getInstance).thenReturn(core);
		return coreMock;
	}

}
