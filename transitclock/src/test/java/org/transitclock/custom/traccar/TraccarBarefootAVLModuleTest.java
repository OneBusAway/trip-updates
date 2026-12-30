package org.transitclock.custom.traccar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.json.JSONObject;
import org.junit.Test;
import org.slf4j.LoggerFactory;
import org.transitclock.db.structs.AvlReport;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

public class TraccarBarefootAVLModuleTest {

	@Test
	public void closesEachSocketAndKeepsForwardingAfterEmptyReplies() throws Exception {
		// Skip the constructor's login to Traccar. Exercise the real forwarding loop.
		var module = mock(TraccarBarefootAVLModule.class, CALLS_REAL_METHODS);
		var first = new AvlReport("bus-1", 0, 29.4241, -98.4936, "Traccar");
		var next = new AvlReport("bus-2", 1000, 29.4241, -98.4936, "Traccar");
		var logger = (Logger) LoggerFactory.getLogger(TraccarBarefootAVLModule.class);
		var events = new ListAppender<ILoggingEvent>();
		events.start();
		logger.addAppender(events);
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
				var executor = Executors.newSingleThreadExecutor()) {
			server.setSoTimeout(4000);
			doReturn(server.getLocalSocketAddress()).when(module).trackerAddress();
			var sender = executor.submit(() -> module.forwardAvlReports(List.of(first, first, next)));
			receive(server, "bus-1", false);
			receive(server, "bus-1", false);
			receive(server, "bus-2", true);
			sender.get(4, TimeUnit.SECONDS);
		} finally {
			logger.detachAppender(events);
			events.stop();
		}
		assertThat(events.list).extracting(ILoggingEvent::getLevel).containsExactly(Level.WARN, Level.INFO);
		assertThat(events.list.get(0).getThrowableProxy()).isNull();
		assertThat(events.list.get(1).getFormattedMessage()).contains("2 dropped samples");
	}

	private static void receive(ServerSocket server, String id, boolean success) throws Exception {
		try (Socket peer = server.accept()) {
			peer.setSoTimeout(3000);
			var reader = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8));
			var sample = new JSONObject(reader.readLine());
			assertThat(sample.getString("id")).isEqualTo(id);
			assertThat(sample.getString("point")).isEqualTo("POINT(-98.4936 29.4241)");
			if (success) {
				peer.getOutputStream().write("SUCCESS\n".getBytes(StandardCharsets.UTF_8));
			} else {
				peer.shutdownOutput();
			}
			assertThat(reader.read()).as("Traccar closed its socket").isEqualTo(-1);
		}
	}
}
