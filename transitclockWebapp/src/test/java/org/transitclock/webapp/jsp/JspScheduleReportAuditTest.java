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
import java.util.List;
import org.junit.Test;

/**
 * Pins schedule report JSPs to render into a page-local container and avoid
 * duplicating fixed element ids across multiple direction/service tables.
 */
public class JspScheduleReportAuditTest {

	private static final Path WEBAPP_ROOT = Paths.get("src/main/webapp");

	@Test
	public void scheduleReportsRenderIntoContainerWithoutDuplicateIds() throws IOException {
		for (String rel : List.of(
				"reports/scheduleHorizStopsReport.jsp",
				"reports/scheduleVertStopsReport.jsp")) {
			String content = new String(
					Files.readAllBytes(WEBAPP_ROOT.resolve(rel)),
					StandardCharsets.UTF_8);
			assertThat(content).as(rel).contains("id=\"scheduleContent\"");
			assertThat(content).as(rel)
					.doesNotContain("$('body')")
					.doesNotContain(".appendTo('body')")
					.doesNotContain("id='scheduleTitle'")
					.doesNotContain("id='dataTable'")
					.doesNotContain(".id = 'headerCell'")
					.doesNotContain(".id = 'stopCell'")
					.doesNotContain(".innerHTML");
		}
	}
}
