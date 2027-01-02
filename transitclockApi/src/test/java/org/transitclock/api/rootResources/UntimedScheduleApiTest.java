/*
 * This file is part of Transitime.org
 *
 * Transitime.org is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License (GPL) as published by the
 * Free Software Foundation, either version 3 of the License, or any later
 * version.
 */
package org.transitclock.api.rootResources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import org.glassfish.jersey.server.ResourceConfig;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.transitclock.api.gtfsRealtime.GtfsRtTestSupport;
import org.transitclock.applications.Core;
import org.transitclock.db.structs.Agency;
import org.transitclock.db.structs.Block;
import org.transitclock.db.structs.Extent;
import org.transitclock.db.structs.Route;
import org.transitclock.db.structs.ScheduleTime;
import org.transitclock.db.structs.Stop;
import org.transitclock.db.structs.StopPath;
import org.transitclock.db.structs.Trip;
import org.transitclock.db.structs.TripPattern;
import org.transitclock.db.webstructs.WebAgency;
import org.transitclock.gtfs.DbConfig;
import org.transitclock.gtfs.TitleFormatter;
import org.transitclock.gtfs.gtfsStructs.GtfsTrip;
import org.transitclock.ipc.clients.ConfigInterfaceFactory;
import org.transitclock.ipc.clients.VehiclesInterfaceFactory;
import org.transitclock.ipc.data.IpcActiveBlock;
import org.transitclock.ipc.data.IpcBlock;
import org.transitclock.ipc.data.IpcSchedule;
import org.transitclock.ipc.data.IpcTrip;
import org.transitclock.ipc.interfaces.ConfigInterface;
import org.transitclock.ipc.interfaces.VehiclesInterface;
import org.transitclock.utils.Time;

/**
 * End-to-end JAX-RS / Jersey serialization regression tests for untimed
 * intermediate stops across {@code trip}, {@code scheduleVertStops},
 * {@code scheduleHorizStops}, and {@code activeBlocks}.
 */
public class UntimedScheduleApiTest extends JaxRsResourceSmokeBase {

	private static final String ROUTE_ID = "R1";
	private static final String DIR_ID = "0";
	private static final String SERVICE_ID = "weekday";
	private static final int CONFIG_REV = 7;

	private IpcTrip ipcTrip;
	private List<IpcSchedule> ipcSchedules;
	private List<IpcActiveBlock> ipcActiveBlocks;

	@Override
	protected Application configure() {
		return new ResourceConfig(TransitimeApi.class);
	}

	@Override
	public void setUp() throws Exception {
		super.setUp();

		List<String> stops = Arrays.asList("S1", "S2", "S3", "S4", "S5");
		TripPattern pattern = mockPattern("pat-1", stops);
		Route route = mockRoute(stops);
		DbConfig dbConfig = mockDbConfig(route, "S1", "S2", "S3", "S4", "S5");

		Trip trip1 = buildTrip("trip-1", pattern, Arrays.asList(
				new ScheduleTime(0, 0),            // midnight
				null,                              // all-untimed across trips -> removed from timetable
				null,                              // null in trip1, timed in trip2
				new ScheduleTime(null, null),      // ScheduleTime(null, null) in trip1, timed in trip2
				new ScheduleTime(600, null)));     // arrival-only

		Trip trip2 = buildTrip("trip-2", pattern, Arrays.asList(
				new ScheduleTime(3600, 3600),
				new ScheduleTime(null, null),      // all-untimed across trips -> removed from timetable
				new ScheduleTime(null, 3720),      // departure-only
				new ScheduleTime(3840, 3860),
				new ScheduleTime(4000, null)));

		Block block = new Block(CONFIG_REV, "blk-1", SERVICE_ID, 0, 4000,
				Arrays.asList(trip1, trip2));

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mock(Core.class);
			when(core.getDbConfig()).thenReturn(dbConfig);
			coreMock.when(Core::isCoreApplication).thenReturn(true);
			coreMock.when(Core::getInstance).thenReturn(core);

			ipcTrip = new IpcTrip(trip1);
			ipcSchedules = IpcSchedule.createSchedules(
					route, Collections.singletonList(block));
			IpcBlock ipcBlock = new IpcBlock(block);
			ipcActiveBlocks = Collections.singletonList(
					new IpcActiveBlock(ipcBlock, 0, Collections.emptyList(), trip1));
		}

		ConfigInterface configIface = mock(ConfigInterface.class);
		when(configIface.getTrip("trip-1")).thenReturn(ipcTrip);
		when(configIface.getSchedules(ROUTE_ID)).thenReturn(ipcSchedules);
		registerFactoryMock(ConfigInterfaceFactory.class, "configInterfaceMap", configIface);

		VehiclesInterface vehiclesIface = mock(VehiclesInterface.class);
		when(vehiclesIface.getActiveBlocks(eq(Collections.singletonList(ROUTE_ID)), anyInt()))
				.thenReturn(ipcActiveBlocks);
		registerFactoryMock(VehiclesInterfaceFactory.class, "vehiclesInterfaceMap", vehiclesIface);

		seedWebAgencyForActiveBlocks();
	}

	private void seedWebAgencyForActiveBlocks() throws Exception {
		Agency agency = mock(Agency.class);
		when(agency.getTime()).thenReturn(new Time(GtfsRtTestSupport.AGENCY_TZ.getID()));
		WebAgency webAgency = mock(WebAgency.class);
		when(webAgency.getAgency()).thenReturn(agency);

		Field mapField = WebAgency.class.getDeclaredField("webAgencyMapCache");
		mapField.setAccessible(true);
		mapField.set(null, Collections.singletonMap(GtfsRtTestSupport.AGENCY, webAgency));
		Field readField = WebAgency.class.getDeclaredField("webAgencyMapCacheReadTime");
		readField.setAccessible(true);
		readField.setLong(null, Long.MAX_VALUE);
		Field orderedField = WebAgency.class.getDeclaredField("webAgencyOrderedList");
		orderedField.setAccessible(true);
		orderedField.set(null, Collections.singletonList(webAgency));

		registerCleanup(GtfsRtTestSupport::clearWebAgencies);
	}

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
		List<StopPath> paths = new ArrayList<>(stopIds.size());
		for (int i = 0; i < stopIds.size(); i++) {
			StopPath path = new StopPath(CONFIG_REV, "path-" + stopIds.get(i),
					stopIds.get(i), i + 1, i == stopIds.size() - 1, ROUTE_ID,
					false, false, false, null, null, null, null);
			path.setLocations(new ArrayList<>());
			paths.add(path);
		}
		TripPattern pattern = mock(TripPattern.class);
		when(pattern.getConfigRev()).thenReturn(CONFIG_REV);
		when(pattern.getId()).thenReturn(patternId);
		when(pattern.getHeadsign()).thenReturn("Downtown");
		when(pattern.getDirectionId()).thenReturn(DIR_ID);
		when(pattern.getRouteId()).thenReturn(ROUTE_ID);
		when(pattern.getRouteShortName()).thenReturn("R1");
		when(pattern.getExtent()).thenReturn(new Extent());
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
		GtfsTrip gtfsTrip = new GtfsTrip(ROUTE_ID, SERVICE_ID, tripId,
				"Downtown", tripId + "-short", DIR_ID, "blk-1", "shape-1");
		Trip trip = new Trip(CONFIG_REV, gtfsTrip, null, "R1", "Downtown",
				new TitleFormatter(null, false));
		List<ScheduleTime> nonNullTimes = new ArrayList<>(times.size());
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
	public void tripEndpointPreservesUntimedStopsInJsonAndXml() {
		Response jsonResp = agencyCommand("trip")
				.queryParam("tripId", "trip-1")
				.request(MediaType.APPLICATION_JSON)
				.get();
		assertThat(jsonResp.getStatus()).isEqualTo(200);
		String json = jsonResp.readEntity(String.class);

		// All 5 stops preserved in order, including consecutive untimed S2 and S3
		assertThat(json).contains("\"stopId\":\"S1\"")
				.contains("\"stopId\":\"S2\"")
				.contains("\"stopId\":\"S3\"")
				.contains("\"stopId\":\"S4\"")
				.contains("\"stopId\":\"S5\"");
		assertThat(json).contains("\"arrivalTime\":\"00:00:00\"")
				.contains("\"departureTime\":\"00:00:00\"")
				.contains("\"arrivalTime\":\"00:10:00\"");
		assertThat(json).doesNotContain("\"null\"");

		Response xmlResp = agencyCommand("trip")
				.queryParam("tripId", "trip-1")
				.request(MediaType.APPLICATION_XML)
				.get();
		assertThat(xmlResp.getStatus()).isEqualTo(200);
		String xml = xmlResp.readEntity(String.class);
		assertThat(xml).startsWith("<?xml");
		assertThat(xml).contains("stopId=\"S2\"").contains("stopId=\"S3\"");
		assertThat(xml).doesNotContain("\"null\"");
	}

	@Test
	public void scheduleVertStopsRetainsPlaceholdersAndRemovesAllUntimedStop() {
		Response jsonResp = agencyCommand("scheduleVertStops")
				.queryParam("r", ROUTE_ID)
				.request(MediaType.APPLICATION_JSON)
				.get();
		assertThat(jsonResp.getStatus()).isEqualTo(200);
		String json = jsonResp.readEntity(String.class);

		// S2 was untimed in all trips so it is removed; S1, S3, S4, S5 remain in order
		assertThat(json).doesNotContain("\"stopId\":\"S2\"");
		int idxS1 = json.indexOf("\"stopId\":\"S1\"");
		int idxS3 = json.indexOf("\"stopId\":\"S3\"");
		int idxS4 = json.indexOf("\"stopId\":\"S4\"");
		int idxS5 = json.indexOf("\"stopId\":\"S5\"");
		assertThat(idxS1).isGreaterThan(-1);
		assertThat(idxS3).isGreaterThan(idxS1);
		assertThat(idxS4).isGreaterThan(idxS3);
		assertThat(idxS5).isGreaterThan(idxS4);

		// Midnight zero and timed entries present; no string "null"
		assertThat(json).contains("\"timeStr\":\"00:00\"").contains("\"timeSecs\":0");
		assertThat(json).contains("\"timeStr\":\"01:02\"").contains("\"timeSecs\":3720");
		assertThat(json).doesNotContain("\"null\"");

		Response xmlResp = agencyCommand("scheduleVertStops")
				.queryParam("r", ROUTE_ID)
				.request(MediaType.APPLICATION_XML)
				.get();
		assertThat(xmlResp.getStatus()).isEqualTo(200);
		String xml = xmlResp.readEntity(String.class);
		assertThat(xml).startsWith("<?xml");
		assertThat(xml).doesNotContain("stopId=\"S2\"");
		assertThat(xml).contains("stopId=\"S3\"").contains("<time/>");
	}

	@Test
	public void scheduleHorizStopsRetainsPlaceholdersAndRemovesAllUntimedStop() {
		Response jsonResp = agencyCommand("scheduleHorizStops")
				.queryParam("r", ROUTE_ID)
				.request(MediaType.APPLICATION_JSON)
				.get();
		assertThat(jsonResp.getStatus()).isEqualTo(200);
		String json = jsonResp.readEntity(String.class);

		assertThat(json).doesNotContain("\"stopId\":\"S2\"");
		assertThat(json).contains("\"stopId\":\"S1\"")
				.contains("\"stopId\":\"S3\"")
				.contains("\"stopId\":\"S4\"")
				.contains("\"stopId\":\"S5\"");
		assertThat(json).contains("\"timeStr\":\"00:00\"").contains("\"timeSecs\":0");
		assertThat(json).doesNotContain("\"null\"");

		Response xmlResp = agencyCommand("scheduleHorizStops")
				.queryParam("r", ROUTE_ID)
				.request(MediaType.APPLICATION_XML)
				.get();
		assertThat(xmlResp.getStatus()).isEqualTo(200);
		String xml = xmlResp.readEntity(String.class);
		assertThat(xml).startsWith("<?xml");
		assertThat(xml).doesNotContain("stopId=\"S2\"");
		assertThat(xml).contains("stopId=\"S3\"").contains("<time/>");
	}

	@Test
	public void activeBlocksEndpointWorksWithUntimedStops() {
		Response jsonResp = agencyCommand("activeBlocks")
				.queryParam("r", ROUTE_ID)
				.request(MediaType.APPLICATION_JSON)
				.get();
		assertThat(jsonResp.getStatus()).isEqualTo(200);
		String json = jsonResp.readEntity(String.class);
		assertThat(json).contains("\"id\":\"blk-1\"")
				.contains("\"id\":\"trip-1\"")
				.contains("\"startTime\":\"00:00:00\"");

		Response xmlResp = agencyCommand("activeBlocks")
				.queryParam("r", ROUTE_ID)
				.request(MediaType.APPLICATION_XML)
				.get();
		assertThat(xmlResp.getStatus()).isEqualTo(200);
		String xml = xmlResp.readEntity(String.class);
		assertThat(xml).startsWith("<?xml")
				.contains("id=\"blk-1\"")
				.contains("id=\"trip-1\"");
	}
}
