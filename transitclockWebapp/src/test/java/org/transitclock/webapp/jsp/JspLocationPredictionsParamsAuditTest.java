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
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

public class JspLocationPredictionsParamsAuditTest {

	@Test
	public void locationPredictionPagesShareTheFormWithDifferentAgencyScopes() throws IOException {
		Path web = Path.of("src/main/webapp");
		Path pages = web.resolve("reports/apiCalls");
		assertThat(Files.readString(pages.resolve("predsByLocApiParams.jsp")))
				.contains("<t:predictionsByLocation allAgencies=\"false\"")
				.doesNotContain("function execute(");
		assertThat(Files.readString(pages.resolve("predsByLocForAllAgenciesApiParams.jsp")))
				.contains("<t:predictionsByLocation allAgencies=\"true\"")
				.doesNotContain("function execute(");

		assertThat(Files.readString(web.resolve("WEB-INF/tags/predictionsByLocation.tag")))
				.contains("${allAgencies} ? apiUrlPrefixAllAgencies : apiUrlPrefix")
				.contains("/command/predictionsByLoc?lat=")
				.doesNotContain("param.allAgencies");
	}
}
