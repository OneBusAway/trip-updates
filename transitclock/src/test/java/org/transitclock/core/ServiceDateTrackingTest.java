package org.transitclock.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.junit.Test;
import org.mockito.MockedStatic;
import org.transitclock.applications.Core;
import org.transitclock.core.dataCache.VehicleStateManager;
import org.transitclock.db.hibernate.DataDbLogger;
import org.transitclock.db.structs.AvlReport;
import org.transitclock.db.structs.Block;
import org.transitclock.db.structs.Location;
import org.transitclock.db.structs.StopPath;
import org.transitclock.db.structs.TravelTimesForStopPath;
import org.transitclock.db.structs.TravelTimesForTrip;
import org.transitclock.db.structs.Trip;
import org.transitclock.db.structs.TripPattern;
import org.transitclock.db.structs.VectorWithHeading;
import org.transitclock.gtfs.DbConfig;
import org.transitclock.testutil.TransitFixtures;
import org.transitclock.utils.Time;

/**
 * Regression tests for Core service-date capture on real initial assignment,
 * retention across midnight and trip transitions, reassignment (including to
 * unknown context), clearing stale context, and GTFS noon-minus-12h epoch math.
 */
public class ServiceDateTrackingTest {

	private static final ZoneId NY = ZoneId.of("America/New_York");

	private static Date nyDate(int year, int month, int day, int hour, int min) {
		return Date.from(ZonedDateTime.of(year, month, day, hour, min, 0, 0, NY).toInstant());
	}

	private static Trip mockMatchedTrip(String tripId, int startSecs, int endSecs,
			StopPath sp0, StopPath sp1) {
		TripPattern pattern = mock(TripPattern.class);
		when(pattern.getStopPath(0)).thenReturn(sp0);
		when(pattern.getStopPath(1)).thenReturn(sp1);
		TravelTimesForStopPath ttsp = mock(TravelTimesForStopPath.class);
		when(ttsp.getStopPathTravelTimeMsec()).thenReturn(60_000);
		TravelTimesForTrip tt = mock(TravelTimesForTrip.class);
		when(tt.getTravelTimesForStopPath(0)).thenReturn(ttsp);
		when(tt.getTravelTimesForStopPath(1)).thenReturn(ttsp);
		when(tt.getTravelTimesForStopPaths()).thenReturn(Arrays.asList(ttsp, ttsp));

		Trip trip = mock(Trip.class);
		when(trip.getId()).thenReturn(tripId);
		when(trip.getStartTime()).thenReturn(startSecs);
		when(trip.getEndTime()).thenReturn(endSecs);
		when(trip.getStopPath(0)).thenReturn(sp0);
		when(trip.getStopPath(1)).thenReturn(sp1);
		when(trip.getTripPattern()).thenReturn(pattern);
		when(trip.getTravelTimes()).thenReturn(tt);
		return trip;
	}

	private static StopPath mockStopPath(VectorWithHeading segment) {
		StopPath sp = mock(StopPath.class);
		when(sp.getSegmentVector(0)).thenReturn(segment);
		when(sp.getSegmentVectors()).thenReturn(Collections.singletonList(segment));
		when(sp.getLength()).thenReturn(segment.length());
		return sp;
	}

	private static Core mockCore(Time time, String serviceId, LocalDate... activeDates) {
		List<LocalDate> active = Arrays.asList(activeDates);
		ServiceUtils serviceUtils = mock(ServiceUtils.class);
		when(serviceUtils.getServiceIdsForDay(any(Date.class))).thenAnswer(inv -> {
			Date d = inv.getArgument(0);
			LocalDate ld = time.getLocalDate(d);
			return active.contains(ld)
					? Collections.singletonList(serviceId)
					: Collections.emptyList();
		});
		when(serviceUtils.getServiceIds(any(Date.class))).thenReturn(Collections.singletonList(serviceId));
		Core core = mock(Core.class);
		when(core.getTime()).thenReturn(time);
		when(core.getServiceUtils()).thenReturn(serviceUtils);
		when(core.getDbLogger()).thenReturn(mock(DataDbLogger.class));
		when(core.getDbConfig()).thenReturn(mock(DbConfig.class));
		when(core.getSystemTime()).thenReturn(1_700_000_000_000L);
		when(core.getSystemDate()).thenReturn(new Date(1_700_000_000_000L));
		return core;
	}

	@Test
	public void initialAssignmentAndReassignmentToUnknownContext_viaAvlProcessor() {
		Time time = new Time("America/New_York");
		VectorWithHeading segment = new VectorWithHeading(
				new Location(38.9, -77.0), new Location(38.9, -76.998));
		StopPath sp0 = mockStopPath(segment);
		StopPath sp1 = mockStopPath(segment);

		Trip t2510 = mockMatchedTrip("t-2510", 25 * 3600 + 10 * 60, 26 * 3600, sp0, sp1);
		Block block2510 = TransitFixtures.blockOf("b-2510", "weekday", t2510);

		// Second block uses a serviceId that is not active on any candidate day -> unknown context
		Trip tUnknown = mockMatchedTrip("t-unknown", 10 * 3600, 11 * 3600, sp0, sp1);
		Block blockUnknown = TransitFixtures.blockOf("b-unknown", "inactive-svc", tUnknown);

		Date avl2510Date = nyDate(2026, 11, 17, 1, 15);
		AvlReport avl1 = mock(AvlReport.class);
		when(avl1.getVehicleId()).thenReturn("veh-assign-1");
		when(avl1.getAssignmentId()).thenReturn("b-2510");
		when(avl1.isBlockIdAssignmentType()).thenReturn(true);
		when(avl1.getDate()).thenReturn(avl2510Date);
		when(avl1.getTime()).thenReturn(avl2510Date.getTime());

		VehicleState vs = VehicleStateManager.getInstance().getVehicleState("veh-assign-1");
		vs.unsetBlock(null);
		vs.setMatch(null);
		vs.setAvlReport(avl1);

		SpatialMatch sm1 = new SpatialMatch(avl1.getTime(), block2510, 0, 0, 0, 0.0, 0.0);
		TemporalMatch tm1 = new TemporalMatch(sm1, new TemporalDifference(0));

		Date avlUnknownDate = nyDate(2026, 11, 17, 10, 30);
		AvlReport avl2 = mock(AvlReport.class);
		when(avl2.getVehicleId()).thenReturn("veh-assign-1");
		when(avl2.getAssignmentId()).thenReturn("t-unknown");
		when(avl2.isTripIdAssignmentType()).thenReturn(true);
		when(avl2.getDate()).thenReturn(avlUnknownDate);
		when(avl2.getTime()).thenReturn(avlUnknownDate.getTime());

		SpatialMatch sm2 = new SpatialMatch(avl2.getTime(), blockUnknown, 0, 0, 0, 0.0, 0.0);
		TemporalMatch tm2 = new TemporalMatch(sm2, new TemporalDifference(0));

		BlockAssigner assigner = mock(BlockAssigner.class);
		when(assigner.getBlockAssignment(avl1)).thenReturn(block2510);
		when(assigner.getBlockAssignment(avl2)).thenReturn(blockUnknown);

		TemporalMatcher temporalMatcher = mock(TemporalMatcher.class);
		when(temporalMatcher.getBestTemporalMatchComparedToSchedule(any(), any()))
				.thenReturn(tm1, tm2);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class);
				MockedStatic<BlockAssigner> assignerMock = mockStatic(BlockAssigner.class);
				MockedStatic<SpatialMatcher> spatialMock = mockStatic(SpatialMatcher.class);
				MockedStatic<TemporalMatcher> temporalMock = mockStatic(TemporalMatcher.class)) {
			Core core = mockCore(time, "weekday", LocalDate.of(2026, 11, 16));
			coreMock.when(Core::getInstance).thenReturn(core);
			assignerMock.when(BlockAssigner::getInstance).thenReturn(assigner);
			spatialMock.when(() -> SpatialMatcher.getSpatialMatches(any(), any(), any(), any()))
					.thenReturn(Collections.singletonList(sm1), Collections.singletonList(sm2));
			temporalMock.when(TemporalMatcher::getInstance).thenReturn(temporalMatcher);

			// Real initial assignment captures 2026-11-16 for 25:10 trip at 2026-11-17 01:15
			boolean assigned = AvlProcessor.getInstance().matchVehicleToAssignment(vs);
			assertThat(assigned).isTrue();
			assertThat(vs.getServiceDate()).isEqualTo(LocalDate.of(2026, 11, 16));
			assertThat(vs.getMatch().getServiceDate()).isEqualTo(LocalDate.of(2026, 11, 16));

			// Reassignment to an unknown context clears prior service date rather than retaining it
			vs.setAvlReport(avl2);
			boolean reassigned = AvlProcessor.getInstance().matchVehicleToAssignment(vs);
			assertThat(reassigned).isTrue();
			assertThat(vs.getServiceDate()).isNull();
			assertThat(vs.getMatch().getServiceDate()).isNull();
		}
	}

	@Test
	public void continuedMatchingInAvlProcessor_retainsServiceDateAcrossMidnightAndTripTransition() {
		Time time = new Time("America/New_York");
		VectorWithHeading segment = new VectorWithHeading(
				new Location(38.9, -77.0), new Location(38.9, -76.998));
		StopPath sp0 = mockStopPath(segment);
		StopPath sp1 = mockStopPath(segment);

		Trip t1 = mockMatchedTrip("t1", 19 * 3600 + 30 * 60, 24 * 3600 + 10 * 60, sp0, sp1);
		Trip t2 = mockMatchedTrip("t2", 24 * 3600 + 15 * 60, 25 * 3600 + 30 * 60, sp0, sp1);
		Block block = TransitFixtures.blockOf("b-1930", "weekday", t1, t2);

		VehicleState vs = new VehicleState("veh-cont-1");
		AvlReport avlBeforeMidnight = mock(AvlReport.class);
		when(avlBeforeMidnight.getVehicleId()).thenReturn("veh-cont-1");
		when(avlBeforeMidnight.getDate()).thenReturn(nyDate(2026, 11, 16, 23, 55));
		when(avlBeforeMidnight.getTime()).thenReturn(nyDate(2026, 11, 16, 23, 55).getTime());
		vs.setAvlReport(avlBeforeMidnight);

		SpatialMatch sm1 = new SpatialMatch(
				avlBeforeMidnight.getTime(), block, 0, 0, 0, 0.0, 0.0);
		vs.setMatch(new TemporalMatch(sm1, new TemporalDifference(0), LocalDate.of(2026, 11, 16)));
		vs.setBlock(block, BlockAssignmentMethod.AVL_FEED_BLOCK_ASSIGNMENT, "b-1930", true);

		// Post-midnight fix transitioning to trip index 1 (t2) at 2026-11-17 00:30
		AvlReport avlAfterMidnight = mock(AvlReport.class);
		when(avlAfterMidnight.getVehicleId()).thenReturn("veh-cont-1");
		when(avlAfterMidnight.getDate()).thenReturn(nyDate(2026, 11, 17, 0, 30));
		when(avlAfterMidnight.getTime()).thenReturn(nyDate(2026, 11, 17, 0, 30).getTime());
		vs.setAvlReport(avlAfterMidnight);

		SpatialMatch sm2 = new SpatialMatch(
				avlAfterMidnight.getTime(), block, 1, 1, 0, 0.0, 0.0);
		TemporalMatch nextMatch = new TemporalMatch(sm2, new TemporalDifference(0));

		TemporalMatcher temporalMatcher = mock(TemporalMatcher.class);
		when(temporalMatcher.getBestTemporalMatch(any(), any())).thenReturn(nextMatch);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class);
				MockedStatic<SpatialMatcher> spatialMock = mockStatic(SpatialMatcher.class);
				MockedStatic<TemporalMatcher> temporalMock = mockStatic(TemporalMatcher.class);
				MockedStatic<RealTimeSchedAdhProcessor> adhMock = mockStatic(RealTimeSchedAdhProcessor.class)) {
			Core core = mockCore(time, "weekday", LocalDate.of(2026, 11, 16));
			coreMock.when(Core::getInstance).thenReturn(core);
			spatialMock.when(() -> SpatialMatcher.getSpatialMatches(vs))
					.thenReturn(Collections.singletonList(sm2));
			temporalMock.when(TemporalMatcher::getInstance).thenReturn(temporalMatcher);
			adhMock.when(() -> RealTimeSchedAdhProcessor.generate(vs))
					.thenReturn(new TemporalDifference(0));

			AvlProcessor.getInstance().matchNewFixForPredictableVehicle(vs);

			assertThat(vs.getServiceDate()).isEqualTo(LocalDate.of(2026, 11, 16));
			assertThat(vs.getMatch().getServiceDate()).isEqualTo(LocalDate.of(2026, 11, 16));

			// Clearing stale context via unsetBlock and setMatch(null)
			vs.unsetBlock(BlockAssignmentMethod.ASSIGNMENT_TERMINATED);
			assertThat(vs.getServiceDate()).isNull();
		}
	}

	@Test
	public void timeGetEpochTimeForServiceDate_matchesGtfsNoonMinus12hSemantics() {
		Time time = new Time("America/New_York");

		// Spring-forward: America/New_York, service date 2026-03-07, 27:00 -> 2026-03-08T08:00:00Z (04:00 EDT)
		assertThat(time.getEpochTimeForServiceDate(LocalDate.of(2026, 3, 7), 27 * 3600))
				.isEqualTo(Instant.parse("2026-03-08T08:00:00Z").toEpochMilli());

		// Fall-back: America/New_York, service date 2025-11-02, 01:30 -> 2025-11-02T06:30:00Z (later 01:30 EST)
		assertThat(time.getEpochTimeForServiceDate(LocalDate.of(2025, 11, 2), 90 * 60))
				.isEqualTo(Instant.parse("2025-11-02T06:30:00Z").toEpochMilli());

		// Standard overnight: 25:10:00 on 2026-11-16 -> 2026-11-17 01:10:00 EST
		assertThat(time.getEpochTimeForServiceDate(LocalDate.of(2026, 11, 16), 25 * 3600 + 10 * 60))
				.isEqualTo(nyDate(2026, 11, 17, 1, 10).getTime());
	}
}
