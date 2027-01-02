package org.transitclock.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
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
import org.transitclock.core.dataCache.VehicleStateManager;
import org.transitclock.db.structs.AvlReport;
import org.transitclock.db.structs.Block;
import org.transitclock.db.structs.Location;
import org.transitclock.db.structs.ScheduleTime;
import org.transitclock.db.structs.StopPath;
import org.transitclock.db.structs.TravelTimesForStopPath;
import org.transitclock.db.structs.Trip;
import org.transitclock.db.structs.TripPattern;
import org.transitclock.db.structs.VectorWithHeading;
import org.transitclock.ipc.data.IpcPrediction;
import org.transitclock.utils.Time;

public class PredictionGeneratorDefaultImplTest {

	@Test
	public void getMaxPredictionsTimeSecs_defaultIs45Minutes() {
		// Config default: 45 * 60 = 2700 seconds.
		assertThat(PredictionGeneratorDefaultImpl.getMaxPredictionsTimeSecs())
				.isEqualTo(45 * 60);
	}

	@Test
	public void getTravelTimeForPath_returnsIndicesTravelTimeWhenStoreFlagOff() {
		// The store-predictions config defaults to false, so the method should
		// just return indices.getTravelTimeForPath() unchanged.
		Indices indices = mock(Indices.class);
		when(indices.getTravelTimeForPath()).thenReturn(12_345);

		PredictionGeneratorDefaultImpl gen = new PredictionGeneratorDefaultImpl();

		long result = gen.getTravelTimeForPath(indices, mock(AvlReport.class),
				mock(VehicleState.class));

		assertThat(result).isEqualTo(12_345L);
	}

	@Test
	public void getStopTimeForPath_delegatesToTravelTimes() {
		TravelTimesForStopPath ttsp = mock(TravelTimesForStopPath.class);
		when(ttsp.getStopTimeMsec()).thenReturn(30_000);

		Trip trip = mock(Trip.class);
		when(trip.getTravelTimesForStopPath(2)).thenReturn(ttsp);

		Indices indices = mock(Indices.class);
		when(indices.getTrip()).thenReturn(trip);
		when(indices.getStopPathIndex()).thenReturn(2);

		PredictionGeneratorDefaultImpl gen = new PredictionGeneratorDefaultImpl();

		long result = gen.getStopTimeForPath(indices, mock(AvlReport.class),
				mock(VehicleState.class));

		assertThat(result).isEqualTo(30_000L);
	}

	@Test
	public void expectedTravelTimeFromMatchToEndOfStopPath_delegatesToTravelTimes() {
		// This path hits a real SpatialMatch-backed TravelTimes call; the
		// simplest way to get signal is to mock the trip + TravelTimesForStopPath
		// the helper will look up.
		TravelTimesForStopPath ttsp = mock(TravelTimesForStopPath.class);
		when(ttsp.getNumberTravelTimeSegments()).thenReturn(1);
		when(ttsp.getTravelTimeSegmentMsec(0)).thenReturn(10_000);
		when(ttsp.getStopPathTravelTimeMsec()).thenReturn(10_000);

		Trip trip = mock(Trip.class);
		when(trip.getTravelTimesForStopPath(0)).thenReturn(ttsp);

		org.transitclock.db.structs.StopPath stopPath =
				mock(org.transitclock.db.structs.StopPath.class);
		when(stopPath.getLength()).thenReturn(100.0);

		SpatialMatch match = mock(SpatialMatch.class);
		when(match.getTrip()).thenReturn(trip);
		when(match.getStopPathIndex()).thenReturn(0);
		when(match.getStopPath()).thenReturn(stopPath);
		when(match.getDistanceAlongStopPath()).thenReturn(0.0); // at start of path

		PredictionGeneratorDefaultImpl gen = new PredictionGeneratorDefaultImpl();

		long result = gen.expectedTravelTimeFromMatchToEndOfStopPath(
				mock(AvlReport.class), match);

		// At start of path, the full 10_000 ms of travel time remains.
		assertThat(result).isEqualTo(10_000L);
	}

	@Test
	public void generate_continuesWithNullDelayWhenEffectiveScheduleDifferenceIsUnavailable() {
		long baseEpoch = 1_700_000_000_000L;
		int baseSecs = 28800;
		ScheduleTime[] times = {
				new ScheduleTime(baseSecs, baseSecs),
				null,
				new ScheduleTime(null, null)
		};
		VehicleState vs = buildVehicleStateForGenerate(times, baseEpoch + 60_000L);

		try (MockedStatic<Core> coreMock = stubCore(baseEpoch, baseSecs);
				MockedStatic<TravelTimes> ttMock = stubTravelTimes();
				MockedStatic<VehicleStateManager> vsmMock = stubVehicleStateManager(vs)) {
			vs.getAvlReport().setTimeProcessed();
			PredictionGeneratorDefaultImpl gen = new PredictionGeneratorDefaultImpl();
			List<IpcPrediction> predictions = gen.generate(vs);

			assertThat(predictions).isNotEmpty();
			assertThat(predictions).allSatisfy(p -> assertThat(p.getDelay()).isNull());
		}
	}

	@Test
	public void generate_setsDelaySecondsWhenEffectiveScheduleDifferenceIsAvailable() {
		long baseEpoch = 1_700_000_000_000L;
		int baseSecs = 28800;
		// Two timed stops 600s apart, 200m path; midpoint (100m) -> effective 300s.
		// AVL at baseEpoch + 330_000 -> 30s late -> delay = 30.
		ScheduleTime[] times = {
				new ScheduleTime(baseSecs, baseSecs),
				new ScheduleTime(baseSecs + 600, null)
		};
		VehicleState vs = buildVehicleStateForGenerate(times, baseEpoch + 330_000L);

		try (MockedStatic<Core> coreMock = stubCore(baseEpoch, baseSecs);
				MockedStatic<TravelTimes> ttMock = stubTravelTimes();
				MockedStatic<VehicleStateManager> vsmMock = stubVehicleStateManager(vs)) {
			vs.getAvlReport().setTimeProcessed();
			PredictionGeneratorDefaultImpl gen = new PredictionGeneratorDefaultImpl();
			List<IpcPrediction> predictions = gen.generate(vs);

			assertThat(predictions).isNotEmpty();
			assertThat(predictions).allSatisfy(p -> assertThat(p.getDelay()).isEqualTo(30));
		}
	}

	private static VehicleState buildVehicleStateForGenerate(
			ScheduleTime[] times, long avlTimeMs) {
		Block block = mock(Block.class);
		Trip trip = mock(Trip.class);
		TripPattern tripPattern = mock(TripPattern.class);
		List<StopPath> stopPaths = new ArrayList<>();

		VectorWithHeading seg = mock(VectorWithHeading.class);
		when(seg.length()).thenReturn(200.0);
		when(seg.locAlongVector(org.mockito.ArgumentMatchers.anyDouble()))
				.thenReturn(new Location(0.0, 0.0));

		TravelTimesForStopPath ttsp = mock(TravelTimesForStopPath.class);
		when(ttsp.getNumberTravelTimeSegments()).thenReturn(1);
		when(ttsp.getTravelTimeSegmentMsec(0)).thenReturn(60_000);
		when(ttsp.getStopPathTravelTimeMsec()).thenReturn(60_000);
		when(ttsp.getStopTimeMsec()).thenReturn(10_000);

		for (int i = 0; i < times.length; i++) {
			StopPath sp = mock(StopPath.class);
			when(sp.getNumberSegments()).thenReturn(1);
			when(sp.getSegmentVector(0)).thenReturn(seg);
			when(sp.getSegmentVectors()).thenReturn(Collections.singletonList(seg));
			when(sp.getLength()).thenReturn(200.0);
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
			when(block.getScheduleTime(0, i)).thenReturn(times[i]);
			when(trip.getStopPath(i)).thenReturn(sp);
			when(trip.getScheduleTime(i)).thenReturn(times[i]);
			when(trip.getTravelTimesForStopPath(i)).thenReturn(ttsp);
			when(tripPattern.getStopPath(i)).thenReturn(sp);
		}

		when(tripPattern.getId()).thenReturn("pattern-1");
		when(tripPattern.getStopPaths()).thenReturn(stopPaths);
		when(trip.getId()).thenReturn("trip-1");
		when(trip.getRouteId()).thenReturn("route-1");
		when(trip.getBlockId()).thenReturn("block-1");
		when(trip.getStartTime()).thenReturn(28800);
		when(trip.getTripPattern()).thenReturn(tripPattern);
		when(trip.getBlock()).thenReturn(block);
		when(trip.getNumberStopPaths()).thenReturn(times.length);
		when(trip.isNoSchedule()).thenReturn(false);
		when(trip.isExactTimesHeadway()).thenReturn(false);

		when(block.getTrips()).thenReturn(Collections.singletonList(trip));
		when(block.getTrip(0)).thenReturn(trip);
		when(block.numTrips()).thenReturn(1);
		when(block.numStopPaths(0)).thenReturn(times.length);
		when(block.isNoSchedule()).thenReturn(false);
		when(block.getId()).thenReturn("block-1");

		SpatialMatch spatialMatch = new SpatialMatch(
				avlTimeMs, block, 0, 1, 0, 0.0, 100.0);
		TemporalMatch match = new TemporalMatch(spatialMatch, new TemporalDifference(0));

		AvlReport avlReport = new AvlReport("veh-1", avlTimeMs, 0.0, 0.0,
				Float.NaN, Float.NaN, "test");

		VehicleState vs = mock(VehicleState.class);
		when(vs.isPredictable()).thenReturn(true);
		when(vs.getVehicleId()).thenReturn("veh-1");
		when(vs.getAvlReport()).thenReturn(avlReport);
		when(vs.getMatch()).thenReturn(match);
		when(vs.getTripCounter()).thenReturn(0);
		when(vs.isDelayed()).thenReturn(false);
		when(vs.isCanceled()).thenReturn(false);
		return vs;
	}

	private static MockedStatic<Core> stubCore(long baseEpoch, int baseSecs) {
		Time time = mock(Time.class);
		when(time.getEpochTime(anyInt(), anyLong()))
				.thenAnswer(inv -> {
					int secs = inv.getArgument(0);
					return baseEpoch + (secs - baseSecs) * 1000L;
				});
		when(time.getEpochTime(anyInt(), any(Date.class)))
				.thenAnswer(inv -> {
					int secs = inv.getArgument(0);
					return baseEpoch + (secs - baseSecs) * 1000L;
				});

		Core core = mock(Core.class);
		when(core.getTime()).thenReturn(time);
		when(core.getSystemTime()).thenReturn(baseEpoch);
		when(core.getSystemDate()).thenReturn(new Date(baseEpoch));

		MockedStatic<Core> coreMock = mockStatic(Core.class);
		coreMock.when(Core::getInstance).thenReturn(core);
		return coreMock;
	}

	private static MockedStatic<TravelTimes> stubTravelTimes() {
		TravelTimes travelTimes = mock(TravelTimes.class);
		when(travelTimes.expectedTravelTimeFromMatchToEndOfStopPath(any(SpatialMatch.class)))
				.thenReturn(60_000);
		when(travelTimes.expectedStopTimeForStopPath(any(Indices.class)))
				.thenReturn(10_000);
		MockedStatic<TravelTimes> ttMock = mockStatic(TravelTimes.class);
		ttMock.when(TravelTimes::getInstance).thenReturn(travelTimes);
		return ttMock;
	}

	private static MockedStatic<VehicleStateManager> stubVehicleStateManager(VehicleState vs) {
		VehicleStateManager vsm = mock(VehicleStateManager.class);
		when(vsm.getVehicleState("veh-1")).thenReturn(vs);
		MockedStatic<VehicleStateManager> vsmMock = mockStatic(VehicleStateManager.class);
		vsmMock.when(VehicleStateManager::getInstance).thenReturn(vsm);
		return vsmMock;
	}
}
