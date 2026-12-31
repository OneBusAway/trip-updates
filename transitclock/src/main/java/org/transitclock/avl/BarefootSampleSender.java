package org.transitclock.avl;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.transitclock.db.structs.AvlReport;

/**
 * Shared helper for sending AVL reports to a Barefoot server.
 */
public final class BarefootSampleSender {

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
			sendSample(new InetSocketAddress(InetAddress.getLocalHost(), DEFAULT_PORT), avlReport);
		} catch (IOException e) {
			logger.warn("Dropping Barefoot sample ({})", e.toString());
		} catch (RuntimeException e) {
			logger.error("Problem when sending samples to barefoot.", e);
		}
	}

	/** Send one position to the configured tracker. The caller decides how to report failures. */
	public static void sendSample(InetSocketAddress tracker, AvlReport report) throws IOException {
		sendSample(tracker, buildSample(report));
	}

	static void sendSample(InetSocketAddress tracker, JSONObject sample) throws IOException {
		if (Thread.currentThread().isInterrupted()) {
			throw new InterruptedIOException("Interrupted before sending Barefoot sample");
		}
		byte[] request = (sample.toString() + "\n").getBytes(StandardCharsets.UTF_8);
		try (Socket client = new Socket()) {
			// SO_TIMEOUT restarts on each read. Bound the whole exchange instead, including
			// partial replies. Closing the socket unblocks the worker on timeout or interruption.
			var response = new FutureTask<>(() -> {
				client.connect(tracker, TIMEOUT_MS);
				client.getOutputStream().write(request);
				return new BufferedReader(new InputStreamReader(
						client.getInputStream(), StandardCharsets.UTF_8)).readLine();
			});
			Thread.startVirtualThread(response);
			String code = response.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
			if (code == null) {
				throw new EOFException("Barefoot server closed the connection without a response");
			}
			if (!"SUCCESS".equals(code)) {
				throw new IOException("Barefoot server did not respond with SUCCESS. Code=" + code);
			}
		} catch (TimeoutException e) {
			throw new SocketTimeoutException("Barefoot exchange timed out");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new InterruptedIOException("Interrupted sending Barefoot sample");
		} catch (ExecutionException e) {
			if (e.getCause() instanceof IOException failure) {
				throw failure;
			}
			if (e.getCause() instanceof RuntimeException failure) {
				throw failure;
			}
			if (e.getCause() instanceof Error failure) {
				throw failure;
			}
			throw new IOException("Barefoot exchange failed", e.getCause());
		}
	}
}
