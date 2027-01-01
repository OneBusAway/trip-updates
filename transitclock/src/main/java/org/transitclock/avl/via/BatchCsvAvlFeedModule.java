/*
 * This file is part of Transitime.org
 * 
 * Transitime.org is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License (GPL) as published by
 * the Free Software Foundation, either version 3 of the License, or
 * any later version.
 *
 * Transitime.org is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Transitime.org .  If not, see <http://www.gnu.org/licenses/>.
 */

package org.transitclock.avl.via;

import java.util.List;

import org.transitclock.db.structs.AvlReport;

/** Replay the legacy VIA format with the standard batch timing and processing. */
public class BatchCsvAvlFeedModule extends org.transitclock.avl.BatchCsvAvlFeedModule {

	public BatchCsvAvlFeedModule(String projectId) {
		super(projectId);
	}

	@Override
	protected List<AvlReport> readReports(String fileName) {
		return new AvlCsvReader(fileName).get();
	}

	@Override
	protected void finishBatch() {
		// VIA is a standalone importer, even when the integration flag is set.
		System.exit(0);
	}
}
