package org.transitclock.avl;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.transitclock.db.structs.AvlReport;

/**
 * Shared helper for sending AVL reports to a local Barefoot server.
 */
final class BarefootSampleSender {

	private static final int DEFAULT_PORT = 1234;
	private static final int TIMEOUT_MS = 1000;

	private BarefootSampleSender() {
	}

	static JSONObject buildSample(AvlReport avlReport) {
		JSONObject report = new JSONObject();
		report.put("id", avlReport.getVehicleId());

		SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm:ssZ");
		report.put("time", df.format(avlReport.getDate()));

		report.put("point", "POINT(" + avlReport.getLon() + " " + avlReport.getLat() + ")");
		return report;
	}

	static void sendUpdate(AvlReport avlReport, Logger logger) {
		try {
			InetAddress host = InetAddress.getLocalHost();
			JSONObject report = buildSample(avlReport);
			sendSample(host, DEFAULT_PORT, report);
		} catch (Exception e) {
			logger.error("Problem when sending samples to barefoot.", e);
		}
	}

	// Both callers send reports in order. Retrying here stalls every later report.
	static void sendSample(InetAddress host, int port, JSONObject sample) throws IOException {
		try (Socket client = new Socket()) {
			client.connect(new InetSocketAddress(host, port), TIMEOUT_MS);
			client.setSoTimeout(TIMEOUT_MS);
			client.getOutputStream().write((sample.toString() + "\n").getBytes(StandardCharsets.UTF_8));

			BufferedReader reader = new BufferedReader(
					new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
			String code = reader.readLine();
			if (code == null) {
				throw new EOFException("Barefoot server closed the connection without a response");
			}
			if (!"SUCCESS".equals(code)) {
				throw new IOException("Barefoot server did not respond with SUCCESS. Code=" + code);
			}
		}
	}
}
