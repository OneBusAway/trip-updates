package org.transitclock.avl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.transitclock.db.structs.AvlReport;

public class BarefootSampleSenderTest {

	private TimeZone originalTimeZone;

	@Before
	public void setUp() {
		originalTimeZone = TimeZone.getDefault();
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
	}

	@After
	public void tearDown() {
		TimeZone.setDefault(originalTimeZone);
	}

	@Test
	public void buildSample_formatsIdTimestampAndWktPoint() {
		long epochMs = Instant.parse("2026-06-01T12:34:56Z").toEpochMilli();
		AvlReport report = new AvlReport("veh-42", epochMs, 29.4241, -98.4936, "CSV");

		JSONObject sample = BarefootSampleSender.buildSample(report);

		assertThat(sample.getString("id")).isEqualTo("veh-42");
		assertThat(sample.getString("time")).isEqualTo("2026-06-01 12:34:56+0000");
		assertThat(sample.getString("point")).isEqualTo("POINT(-98.4936 29.4241)");
	}

	@Test
	public void closesConnectionAfterSuccess() throws Exception {
		exchange("SUCCESS");
	}

	@Test
	public void reportsMissingResponseAsIoFailure() {
		assertThatThrownBy(() -> exchange(null)).isInstanceOf(EOFException.class);
	}

	@Test
	public void rejectsUnexpectedResponse() {
		assertThatThrownBy(() -> exchange("ERROR"))
				.isInstanceOf(IOException.class)
				.hasMessageContaining("ERROR");
	}

	@Test(timeout = 5000)
	public void doesNotRetryAnUnavailableTracker() throws IOException {
		// Reserve a local port without listening on it.
		try (Socket unused = new Socket()) {
			InetAddress local = InetAddress.getLoopbackAddress();
			unused.bind(new InetSocketAddress(local, 0));
			assertThatThrownBy(() -> BarefootSampleSender.sendSample(local, unused.getLocalPort(), new JSONObject()))
					.isInstanceOf(IOException.class);
		}
	}

	@Test(timeout = 5000)
	public void timesOutWhenTrackerDoesNotReply() throws IOException {
		InetAddress local = InetAddress.getLoopbackAddress();
		try (ServerSocket silent = new ServerSocket(0, 1, local)) {
			assertThatThrownBy(() -> BarefootSampleSender.sendSample(local, silent.getLocalPort(), new JSONObject()))
					.isInstanceOf(SocketTimeoutException.class);
		}
	}

	private static void exchange(String response) throws Exception {
		InetAddress local = InetAddress.getLoopbackAddress();
		JSONObject sample = new JSONObject().put("id", "veh-42");
		try (ServerSocket server = new ServerSocket(0, 1, local);
				var executor = Executors.newSingleThreadExecutor()) {
			server.setSoTimeout(5000);
			var tracker = executor.submit(() -> {
				try (Socket peer = server.accept()) {
					peer.setSoTimeout(5000);
					BufferedReader input = new BufferedReader(
							new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8));
					assertThat(input.readLine()).isEqualTo(sample.toString());
					if (response == null) {
						peer.shutdownOutput();
					} else {
						peer.getOutputStream().write((response + "\n").getBytes(StandardCharsets.UTF_8));
					}
					assertThat(input.read()).as("sender closed the socket").isEqualTo(-1);
				}
				return null;
			});
			try {
				BarefootSampleSender.sendSample(local, server.getLocalPort(), sample);
			} finally {
				tracker.get(6, TimeUnit.SECONDS);
			}
		}
	}
}
