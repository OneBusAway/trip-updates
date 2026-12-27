/*
 * This file is part of Transitime.org
 *
 * Transitime.org is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License (GPL) as published by the
 * Free Software Foundation, either version 3 of the License, or any later
 * version.
 */
package org.transitclock.webapp.jsp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * Ensures {@code maps/smartphoneMap.jsp} relies on the configured
 * {@code transitclock.apikey} injected via {@code template/includes.jsp}
 * instead of shipping a hard-coded API key.
 */
public class SmartphoneMapSecurityAuditTest {

	private static final Path WEBAPP_ROOT = Paths.get("src/main/webapp");

	@Test
	public void smartphoneMapDoesNotHardcodeApiKey() throws IOException {
		String smartphoneMap = new String(
				Files.readAllBytes(WEBAPP_ROOT.resolve("maps/smartphoneMap.jsp")),
				StandardCharsets.UTF_8);
		assertThat(smartphoneMap)
				.doesNotContain("5ec0de94")
				.doesNotContain("var apiKey =")
				.contains("<t:layout bare=\"true\">");

		String layoutTag = new String(
				Files.readAllBytes(WEBAPP_ROOT.resolve("WEB-INF/tags/layout.tag")),
				StandardCharsets.UTF_8);
		assertThat(layoutTag).contains("<%@ include file=\"/template/includes.jsp\" %>");

		String includes = new String(
				Files.readAllBytes(WEBAPP_ROOT.resolve("template/includes.jsp")),
				StandardCharsets.UTF_8);
		assertThat(includes)
				.contains("System.getProperty(\"transitclock.apikey\")")
				.contains("IllegalStateException");
	}
}
