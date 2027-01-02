import { expect, it, vi } from 'vitest';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

const webapp = path.resolve(import.meta.dirname, '../src/main/webapp');
const read = file => fs.readFileSync(path.join(webapp, file), 'utf8');

it.each(['map/map.jsp', 'maps/map.jsp', 'maps/smartphoneMap.jsp'])(
  '%s loads the shared vehicle code and its rotated marker plugin',
  page => {
    const jsp = read(page);
    for (const fragment of ['vehicleMarkers', 'vehicleAnimation']) {
      expect(jsp).toContain(`/WEB-INF/jspf/${fragment}.jspf`);
    }
    const plugin = path.posix.relative(path.posix.dirname(page), 'maps/javascript/leafletRotatedMarker.js');
    expect(jsp).toContain(`src="${plugin}"`);
  }
);

it('keeps the smartphone script from overriding the shared functions', () => {
  const context = {};
  vm.runInNewContext(read('maps/javascript/map.js'), context);
  expect(context.createVehicleMarker).toBeUndefined();
  expect(context.updateVehicleMarker).toBeUndefined();
  expect(context.animateVehicle).toBeUndefined();
});

it.each([
  ['desktop', { opacity: 0.3 }, 1],
  ['smartphone', { opacity: 0.3, clickable: false }, 0],
])('respects %s popup behavior for minor vehicles', (_page, options, handlers) => {
  const marker = (_loc, opts) => ({
    options: { ...opts },
    on: vi.fn(),
    addTo() { return this; },
    setIcon() { return this; },
    setLatLng() { return this; },
  });
  const context = {
    L: { latLng: vi.fn(), circleMarker: marker, rotatedMarker: marker, marker },
    map: {}, arrowIcon: {}, getIconForVehicle: vi.fn(),
    getVehicleMarkerOptions: () => options,
    getVehicleMarkerBackgroundOptions: vi.fn(),
  };
  vm.runInNewContext(read('WEB-INF/jspf/vehicleMarkers.jspf'), context);
  const vehicle = context.createVehicleMarker({ uiType: 'minor', loc: { lat: 1, lon: 2, heading: 90 } });
  expect(vehicle.on).toHaveBeenCalledTimes(handlers);
});
