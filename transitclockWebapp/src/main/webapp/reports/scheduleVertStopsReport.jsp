<%-- Displays the schedule for a route--%>
<%@ page import="org.transitclock.utils.web.WebUtils" %>
<%
String agencyId = request.getParameter("a");
if (agencyId == null || agencyId.isEmpty()) {
    response.getWriter().write("You must specify agency in query string (e.g. ?a=mbta)");
    return;
}
pageContext.setAttribute("ajaxDataString", WebUtils.getAjaxDataString(request));
%>
<t:layout>
  <jsp:attribute name="title">Schedule Report</jsp:attribute>
  <jsp:attribute name="head">
  <style>
  .scheduleTitle {
  	font-size: x-large;
  	margin-top: 30px;
  	margin-bottom: 6px;
  	text-align: center;
  }

  .dataTable {
	font-size: 8pt;
    text-align: center;
  }

  .headerCell, .stopCell {
  	font-weight: bold;
  	background-color: #F2F5F7;
  }

  .stopCell {
  	white-space: nowrap;
  	text-align: left;
  }

  </style>

  <script type="text/javascript" src="https://www.google.com/jsapi"></script>

  <script type="text/javascript">
      function dataReadCallback(jsonData) {
          var container = $('#scheduleContent').empty();

	      // Set the title now that have the route name from the API
	      $('#title').text('Schedule for ' + jsonData.routeName);

	      // Go through all service classes and directions for route
    	  for (var i=0; i<jsonData.schedule.length; ++i) {
    		  var schedule = jsonData.schedule[i];

    		  // Create title for schedule
    		  $('<div class="scheduleTitle"></div>')
    		      .text('Direction: ' + schedule.directionId + ', Service: ' + schedule.serviceName)
    		      .appendTo(container);

    		  var table = $('<table class="dataTable"></table>').appendTo(container)[0];

    		  // Create the columns. First column is stop name. And then there
    		  // is one column per trip.
    		  var headerRow = table.insertRow(0);
    		  headerRow.insertCell(0).className = 'headerCell';
    		  for (var j=0; j<schedule.trip.length; ++j) {
    			  var trip = schedule.trip[j];
    			  var tripName = trip.tripShortName;
    			  if (tripName == null)
    				  tripName = trip.tripId;
    			  var tripNameTooLong = tripName.length > 6;

    	    	  var headerCell = headerRow.insertCell(j+1);
    	    	  headerCell.className = 'headerCell';
    	    	  headerCell.textContent = tripNameTooLong ? "Block" : "Trip";
    	    	  headerCell.appendChild(document.createElement("br"));
    	    	  headerCell.appendChild(document.createTextNode(tripNameTooLong ? trip.blockId : tripName));
    		  }

    		  // Add data for each row for the schedule. This is a bit complicated
    		  // because the API provides data per trip but want each row in the
    		  // schedule to be for a particular stop for all trips.
    		  for (var stopIdx=0; stopIdx<schedule.timesForStop.length; ++stopIdx) {
        		  var row = table.insertRow(stopIdx+1);

        		  var timesForStop = schedule.timesForStop[stopIdx];

        		  // Add stop name to row
        		  var headerCell = row.insertCell(0);
        		  headerCell.className = 'stopCell';
        		  headerCell.textContent = timesForStop.stopName;

        		  // Add the times for the stop to the row
    			  for (var tripIdx=0; tripIdx<timesForStop.time.length; ++tripIdx) {
    				  var time = timesForStop.time[tripIdx];
    				  row.insertCell(tripIdx+1).textContent = time.timeStr ? time.timeStr : '';
    			  }
    		  }
    	  }
      }

      $( document ).ready(function() {
    	  $.ajax({
    	      	// The page being requested
    		  	url: apiUrlPrefix + "/command/scheduleVertStops",
    	      	// Pass in query string parameters to page being requested
    	      	data: {${ajaxDataString}},
    	    	// Needed so that parameters passed properly to page being requested
    	    	traditional: true,
    	        dataType:"json",
				success: dataReadCallback
    	  });
      });

  </script>
  </jsp:attribute>
  <jsp:body>
<div id="title"></div>
<div id="scheduleContent"></div>
  </jsp:body>
</t:layout>
