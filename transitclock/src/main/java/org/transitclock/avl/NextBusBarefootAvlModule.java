package org.transitclock.avl;

import java.util.Collection;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.transitclock.db.structs.AvlReport;

public class NextBusBarefootAvlModule extends NextBusAvlModule {
	private static final Logger logger = LoggerFactory
			.getLogger(NextBusBarefootAvlModule.class);
	public NextBusBarefootAvlModule(String agencyId) {
		super(agencyId);		
	}

	@Override
	protected void processAvlReports(Collection<AvlReport> avlReports) {
		forwardAvlReports(avlReports);
	}
	
	
	protected void forwardAvlReports(Collection<AvlReport> avlReportsReadIn) {
		for(AvlReport avlReport:avlReportsReadIn)
		{
			sendUpdate(avlReport);
		}
	}
	
	public void sendUpdate(AvlReport avlReport) {
		BarefootSampleSender.sendUpdate(avlReport, logger);
	}
}
