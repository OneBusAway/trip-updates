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
 * Audits legacy JSPs and tag files addressed by #30 to ensure dynamic output
 * in HTML attributes, inline scripts, and DOM/popup sinks remains escaped.
 */
public class JspXssAuditTest {

	private static final Path WEBAPP_ROOT = Paths.get("src/main/webapp");

	@Test
	public void legacyJspsEscapeDynamicOutput() throws IOException {
		String paramsTag = read(WEBAPP_ROOT.resolve("WEB-INF/tags/reportsParamsForm.tag"));
		assertThat(paramsTag)
				.doesNotContain("name=\"a\" value=\"${param.a}\"")
				.contains("<c:out value='${param.a}'/>");

		String perfTable = read(WEBAPP_ROOT.resolve("reports/routePerformanceTable.jsp"));
		assertThat(perfTable)
				.doesNotContain("name=\"a\" value=\"${param.a}\"")
				.contains("<c:out value='${param.a}'/>");

		for (String chart : List.of(
				"reports/predAccuracyRangeChart.jsp",
				"reports/predAccuracyScatterChart.jsp",
				"reports/predAccuracyIntervalsChart.jsp")) {
			String content = read(WEBAPP_ROOT.resolve(chart));
			assertThat(content).as(chart)
					.doesNotContain("title: '${chartTitle}'")
					.doesNotContain("\"${queryParamsString}\"")
					.contains("chartTitleJs");
		}

		String rangeChart = read(WEBAPP_ROOT.resolve("reports/predAccuracyRangeChart.jsp"));
		assertThat(rangeChart)
				.contains("queryParamsStringJs")
				.doesNotContain("getElementById('summary').innerHTML =");

		String byRoute = read(WEBAPP_ROOT.resolve("reports/schAdhByRouteChart.jsp"));
		assertThat(byRoute)
				.doesNotContain("${chartSubtitle}")
				.contains("<c:out value=\"${subtitleTolerance}\"/>")
				.contains("<c:out value=\"${subtitleRange}\"/>");

		String byStop = read(WEBAPP_ROOT.resolve("reports/schAdhByStopChart.jsp"));
		assertThat(byStop)
				.doesNotContain("${chartParams}")
				.doesNotContain("?r=${routeIdParam}")
				.doesNotContain("$(\"#title\").html(")
				.doesNotContain("$(\"#subtitle\").html(")
				.contains("encodeURIComponent('${routeIdParamJs}')");

		String byTime = read(WEBAPP_ROOT.resolve("reports/schAdhByTimeChart.jsp"));
		assertThat(byTime)
				.doesNotContain("${chartSubtitle}")
				.doesNotContain("-${allowableLate}")
				.doesNotContain("< ${allowableEarly}")
				.doesNotContain("${allowableEarly} > 0")
				.doesNotContain("?r=${routeIdParam}")
				.doesNotContain("$(\"#title\").html(")
				.contains("allowableEarlyNum")
				.contains("allowableLateNum")
				.contains("encodeURIComponent('${routeIdParamJs}')");

		for (String tableReport : List.of(
				"reports/lastAvlReport.jsp",
				"reports/vehicleEventReport.jsp")) {
			String content = read(WEBAPP_ROOT.resolve(tableReport));
			assertThat(content).as(tableReport)
					.doesNotContain(".innerHTML =")
					.contains(".textContent =");
		}

		String schAdhMap = read(WEBAPP_ROOT.resolve("maps/schAdhMap.jsp"));
		assertThat(schAdhMap)
				.contains("escapeHtml(vehicle.id)")
				.contains("escapeHtml(vehicle.routeName)")
				.contains("escapeHtml(vehicle.headsign)")
				.contains("escapeHtml(vehicle.schAdhStr)")
				.contains("escapeHtml(vehicle.block)")
				.contains("escapeHtml(vehicle.driver)");

		String serverStatus = read(WEBAPP_ROOT.resolve("status/serverStatus.jsp"));
		assertThat(serverStatus)
				.contains("<c:out value=\"${agencyName}\"/>")
				.contains("<c:url var=\"refreshUrl\"")
				.contains("<c:param name=\"a\" value=\"${agencyId}\"/>");

		String includes = read(WEBAPP_ROOT.resolve("template/includes.jsp"));
		assertThat(includes)
				.doesNotContain("<%= apikey %>")
				.doesNotContain("<%= request.getParameter(\"a\") %>")
				.contains("WebUtils.escapeJsString");
	}

	private static String read(Path p) throws IOException {
		return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
	}
}
