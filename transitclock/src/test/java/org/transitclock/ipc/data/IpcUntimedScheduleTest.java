/*
 * This file is part of Transitime.org
 *
 * Transitime.org is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License (GPL) as published by the
 * Free Software Foundation, either version 3 of the License, or any later
 * version.
 */
package org.transitclock.ipc.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;
import org.mockito.MockedStatic;
import org.transitclock.applications.Core;
import org.transitclock.db.structs.Block;
import org.transitclock.db.structs.Route;
import org.transitclock.db.structs.ScheduleTime;
import org.transitclock.db.structs.Stop;
import org.transitclock.db.structs.StopPath;
import org.transitclock.db.structs.Trip;
import org.transitclock.db.structs.TripPattern;
import org.transitclock.gtfs.DbConfig;
import org.transitclock.testutil.TransitFixtures;

/**
 * Regression tests for IPC trip, schedule, and block construction when
 * intermediate stops are untimed (both {@code null} {@link ScheduleTime}
 * elements as reloaded by Hibernate and {@code ScheduleTime(null, null)}).
 */
public class IpcUntimedScheduleTest {

	private static final String ROUTE_ID = "R1";
	private static final String DIR_ID = "0";
	private static final String SERVICE_ID = "weekday";

	private static DbConfig mockDbConfig(Route route, String... stopIds) {
		DbConfig dbConfig = mock(DbConfig.class);
		when(dbConfig.getRouteById(ROUTE_ID)).thenReturn(route);
		for (String stopId : stopIds) {
			Stop stop = mock(Stop.class);
			when(stop.getId()).thenReturn(stopId);
			when(stop.getName()).thenReturn("Name-" + stopId);
			when(dbConfig.getStop(stopId)).thenReturn(stop);
		}
		return dbConfig;
	}

	private static TripPattern mockPattern(String patternId, List<String> stopIds) {
		List<StopPath> paths = new java.util.ArrayList<>(stopIds.size());
		for (int i = 0; i < stopIds.size(); i++) {
			paths.add(TransitFixtures.stopPath(
					TransitFixtures.DEFAULT_CONFIG_REV,
					"path-" + stopIds.get(i),
					stopIds.get(i),
					i + 1,
					ROUTE_ID,
					i == stopIds.size() - 1,
					false, false, false, null));
		}

		TripPattern pattern = mock(TripPattern.class);
		when(pattern.getConfigRev()).thenReturn(TransitFixtures.DEFAULT_CONFIG_REV);
		when(pattern.getId()).thenReturn(patternId);
		when(pattern.getHeadsign()).thenReturn("Downtown");
		when(pattern.getDirectionId()).thenReturn(DIR_ID);
		when(pattern.getRouteId()).thenReturn(ROUTE_ID);
		when(pattern.getRouteShortName()).thenReturn("R1");
		when(pattern.getShapeId()).thenReturn("shape-1");
		when(pattern.getStopPaths()).thenReturn(paths);
		for (int i = 0; i < paths.size(); i++) {
			when(pattern.getStopPath(i)).thenReturn(paths.get(i));
			when(pattern.getStopId(i)).thenReturn(stopIds.get(i));
		}
		return pattern;
	}

	private static Route mockRoute(List<String> orderedStopIds) {
		Route route = mock(Route.class);
		when(route.getId()).thenReturn(ROUTE_ID);
		when(route.getName()).thenReturn("Route 1");
		when(route.getShortName()).thenReturn("R1");
		when(route.getLongName()).thenReturn("Route 1 Long");
		when(route.getType()).thenReturn("3");
		Map<String, List<String>> byDir = new HashMap<>();
		byDir.put(DIR_ID, orderedStopIds);
		when(route.getOrderedStopsByDirection()).thenReturn(byDir);
		return route;
	}

	private static Trip buildTrip(String tripId, TripPattern pattern,
			List<ScheduleTime> times) {
		Trip trip = TransitFixtures.trip(
				TransitFixtures.gtfsTrip(ROUTE_ID, SERVICE_ID, tripId,
						"Downtown", tripId + "-short", DIR_ID,
						"block-1", "shape-1"));
		List<ScheduleTime> nonNullTimes = new java.util.ArrayList<>(times.size());
		for (ScheduleTime st : times) {
			nonNullTimes.add(st != null ? st : new ScheduleTime(null, null));
		}
		trip.addScheduleTimes(nonNullTimes);
		for (int i = 0; i < times.size(); i++) {
			if (times.get(i) == null) {
				trip.getScheduleTimes().set(i, null);
			}
		}
		trip.setTripPattern(pattern);
		return trip;
	}

	@Test
	public void ipcTripPreservesUntimedStopsForBothNullRepresentations() {
		List<String> stops = Arrays.asList("S1", "S2", "S3", "S4", "S5");
		TripPattern pattern = mockPattern("pat-1", stops);
		Route route = mockRoute(stops);
		DbConfig dbConfig = mockDbConfig(route, "S1", "S2", "S3", "S4", "S5");

		Trip trip = buildTrip("trip-untimed", pattern, Arrays.asList(
				new ScheduleTime(0, 0),            // midnight control
				null,                              // Hibernate-reloaded null
				new ScheduleTime(null, null),      // consecutive ScheduleTime(null, null)
				new ScheduleTime(null, 28920),     // departure-only
				new ScheduleTime(29100, null)));   // arrival-only

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mock(Core.class);
			when(core.getDbConfig()).thenReturn(dbConfig);
			coreMock.when(Core::isCoreApplication).thenReturn(true);
			coreMock.when(Core::getInstance).thenReturn(core);

			IpcTrip ipcTrip = new IpcTrip(trip);
			List<IpcSchedTimes> schedTimes = ipcTrip.getScheduleTimes();

			assertThat(schedTimes).hasSize(5);
			assertThat(schedTimes).extracting(IpcSchedTimes::getStopId)
					.containsExactly("S1", "S2", "S3", "S4", "S5");
			assertThat(schedTimes).extracting(IpcSchedTimes::getStopName)
					.containsExactly("Name-S1", "Name-S2", "Name-S3", "Name-S4", "Name-S5");

			// Midnight zero preserved
			assertThat(schedTimes.get(0).getArrivalTime()).isEqualTo(0);
			assertThat(schedTimes.get(0).getDepartureTime()).isEqualTo(0);

			// Both missing-time representations remain null
			assertThat(schedTimes.get(1).getArrivalTime()).isNull();
			assertThat(schedTimes.get(1).getDepartureTime()).isNull();
			assertThat(schedTimes.get(2).getArrivalTime()).isNull();
			assertThat(schedTimes.get(2).getDepartureTime()).isNull();

			// Departure-only and arrival-only preserved
			assertThat(schedTimes.get(3).getArrivalTime()).isNull();
			assertThat(schedTimes.get(3).getDepartureTime()).isEqualTo(28920);
			assertThat(schedTimes.get(4).getArrivalTime()).isEqualTo(29100);
			assertThat(schedTimes.get(4).getDepartureTime()).isNull();
		}
	}

	@Test
	public void ipcScheduleRetainsPlaceholderWhenTimedInAnotherTripAndRemovesAllUntimedStop() {
		// S1: timed in both
		// S2: untimed in ALL trips -> must be removed from every trip
		// S3: null in trip1, timed in trip2 -> must remain as placeholder in trip1
		// S4: ScheduleTime(null, null) in trip1, timed in trip2 -> must remain as placeholder in trip1
		// S5: timed in both (arrival-only / midnight control)
		List<String> stops = Arrays.asList("S1", "S2", "S3", "S4", "S5");
		TripPattern pattern = mockPattern("pat-1", stops);
		Route route = mockRoute(stops);
		DbConfig dbConfig = mockDbConfig(route, "S1", "S2", "S3", "S4", "S5");

		Trip trip1 = buildTrip("t1", pattern, Arrays.asList(
				new ScheduleTime(0, 0),
				null,
				null,
				new ScheduleTime(null, null),
				new ScheduleTime(600, null)));

		Trip trip2 = buildTrip("t2", pattern, Arrays.asList(
				new ScheduleTime(3600, 3600),
				new ScheduleTime(null, null),
				new ScheduleTime(null, 3720),
				new ScheduleTime(3840, 3860),
				new ScheduleTime(4000, null)));

		Block block = TransitFixtures.blockOf("blk-1", SERVICE_ID, trip1, trip2);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mock(Core.class);
			when(core.getDbConfig()).thenReturn(dbConfig);
			coreMock.when(Core::isCoreApplication).thenReturn(true);
			coreMock.when(Core::getInstance).thenReturn(core);

			List<IpcSchedule> schedules = IpcSchedule.createSchedules(
					route, Collections.singletonList(block));
			assertThat(schedules).hasSize(1);

			List<IpcSchedTrip> schedTrips = schedules.get(0).getIpcSchedTrips();
			assertThat(schedTrips).hasSize(2);
			assertThat(schedTrips.get(0).getTripId()).isEqualTo("t1");
			assertThat(schedTrips.get(1).getTripId()).isEqualTo("t2");

			// S2 was untimed in all trips so it is removed; S1, S3, S4, S5 remain
			assertThat(schedTrips.get(0).getSchedTimes())
					.extracting(IpcSchedTime::getStopId)
					.containsExactly("S1", "S3", "S4", "S5");
			assertThat(schedTrips.get(1).getSchedTimes())
					.extracting(IpcSchedTime::getStopId)
					.containsExactly("S1", "S3", "S4", "S5");

			assertThat(schedTrips.get(0).getSchedTimes())
					.extracting(IpcSchedTime::getTimeOfDay)
					.containsExactly(0, null, null, 600);
			assertThat(schedTrips.get(1).getSchedTimes())
					.extracting(IpcSchedTime::getTimeOfDay)
					.containsExactly(3600, 3720, 3860, 4000);
		}
	}

	@Test
	public void ipcBlockAndActiveBlockConstructWithUntimedStops() {
		List<String> stops = Arrays.asList("S1", "S2", "S3", "S4");
		TripPattern pattern = mockPattern("pat-1", stops);
		Route route = mockRoute(stops);
		DbConfig dbConfig = mockDbConfig(route, "S1", "S2", "S3", "S4");

		Trip trip = buildTrip("t-block", pattern, Arrays.asList(
				new ScheduleTime(28800, 28800),
				null,
				new ScheduleTime(null, null),
				new ScheduleTime(29100, null)));
		Block block = TransitFixtures.blockOf("blk-active", SERVICE_ID, trip);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mock(Core.class);
			when(core.getDbConfig()).thenReturn(dbConfig);
			coreMock.when(Core::isCoreApplication).thenReturn(true);
			coreMock.when(Core::getInstance).thenReturn(core);

			IpcBlock ipcBlock = new IpcBlock(block);
			IpcActiveBlock activeBlock = new IpcActiveBlock(
					ipcBlock, 0, Collections.emptyList(), trip);

			assertThat(activeBlock.getBlock().getId()).isEqualTo("blk-active");
			assertThat(activeBlock.getBlock().getTrips()).hasSize(1);
			List<IpcSchedTimes> times = activeBlock.getBlock().getTrips().get(0)
					.getScheduleTimes();
			assertThat(times).hasSize(4);
			assertThat(times.get(0).getDepartureTime()).isEqualTo(28800);
			assertThat(times.get(1).getArrivalTime()).isNull();
			assertThat(times.get(1).getDepartureTime()).isNull();
			assertThat(times.get(2).getArrivalTime()).isNull();
			assertThat(times.get(2).getDepartureTime()).isNull();
			assertThat(times.get(3).getArrivalTime()).isEqualTo(29100);
		}
	}
}
