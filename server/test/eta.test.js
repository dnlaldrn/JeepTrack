import { test } from 'node:test';
import assert from 'node:assert/strict';
import { buildRoute, pointAt } from '../src/geo.js';
import { EtaEngine } from '../src/eta.js';

// Straight ~2000 m route north; stops at 0 / 1000 / 2000 m.
const route = buildRoute([[121, 13.7], [121, 13.718]]);
const stops = [0, 1000, 2000].map((m, i) => ({ id: i + 1, name: `S${i + 1}`, order_no: i + 1, route_m: m, ...pointAt(route, m) }));
const DEFAULT = 15 / 3.6;
const T0 = 1_800_000_000_000;
const near = (a, b, tol = 1) => assert.ok(Math.abs(a - b) <= tol, `${a} not within ${tol} of ${b}`);

let seq = 0;
function row(m, tsMs, extra = {}) {
  const p = pointAt(route, m);
  return { jeep_id: 101, seq: ++seq, ts: new Date(tsMs), lat: p.lat, lon: p.lon, speed_mps: 5, accuracy_m: 5, source: 'mqtt', eta_eligible: true, ...extra };
}
const engine = () => new EtaEngine({ route, stops });
const etaTo = (e, stopId, now) => e.etasForStop(stopId, now).find((x) => x.jeep_id === 101)?.eta_s;

test('ETA with default speeds: 500 m → stop 3 = 120 + 240 + 20 dwell = 380 s', () => {
  const e = engine();
  e.update(row(500, T0), T0);
  near(etaTo(e, 3, T0), 500 / DEFAULT + 1000 / DEFAULT + 20);
  near(etaTo(e, 3, T0), 380);
});

test('ETA to the next stop has no dwell: 120 s', () => {
  const e = engine();
  e.update(row(500, T0), T0);
  near(etaTo(e, 2, T0), 120);
});

test('stops behind the jeep do not list it', () => {
  const e = engine();
  e.update(row(500, T0), T0);
  assert.equal(etaTo(e, 1, T0), undefined);
});

test('first observed speed seeds the segment EWMA, later ones blend with α = 0.3', () => {
  const e = engine();
  e.update(row(100, T0), T0);
  e.update(row(200, T0 + 10_000), T0 + 10_000);
  near(e.segmentSpeed(0, T0 + 10_000), 10, 0.05);
  e.update(row(250, T0 + 20_000), T0 + 20_000);
  near(e.segmentSpeed(0, T0 + 20_000), 0.3 * 5 + 0.7 * 10, 0.05); // 8.5
});

test('segment speed older than 30 min falls back to default', () => {
  const e = engine();
  e.update(row(100, T0), T0);
  e.update(row(200, T0 + 10_000), T0 + 10_000);
  near(e.segmentSpeed(0, T0 + 10_000 + 31 * 60_000), DEFAULT, 0.01);
});

test('segment speed never drops below the 1 m/s floor', () => {
  const e = engine();
  e.update(row(100, T0), T0);
  e.update(row(100.5, T0 + 10_000), T0 + 10_000);
  near(e.segmentSpeed(0, T0 + 10_000), 1, 0.001);
});

test('out-of-order point (ts <= last) is ignored and does not move the jeep back', () => {
  const e = engine();
  e.update(row(800, T0), T0);
  assert.equal(e.update(row(300, T0 - 5_000), T0 + 1_000), null);
  near(e.jeeps(T0 + 1_000)[0].route_m, 800);
  near(e.segmentSpeed(0, T0 + 1_000), DEFAULT, 0.01);
});

test('large backwards jump starts a new trip without a speed sample', () => {
  const e = engine();
  e.update(row(1900, T0), T0);
  e.update(row(50, T0 + 10_000), T0 + 10_000);
  near(e.segmentSpeed(0, T0 + 10_000), DEFAULT, 0.01);
  near(e.segmentSpeed(1, T0 + 10_000), DEFAULT, 0.01);
  near(etaTo(e, 3, T0 + 10_000), 950 / DEFAULT + 1000 / DEFAULT + 20);
});

const eastOf = (m, metres) => ({ lon: pointAt(route, m).lon + (metres / (6371008.8 * Math.cos((13.7 * Math.PI) / 180))) * (180 / Math.PI) });

test('point more than 40 m off the route is shown as off-route with no ETA', () => {
  const e = engine();
  const v = e.update(row(500, T0, eastOf(500, 50)), T0);
  assert.equal(v.on_route, false);
  assert.equal(v.route_m, null);
  assert.equal(e.jeeps(T0).length, 1);
  assert.equal(etaTo(e, 3, T0), undefined);
});

test('non-eta-eligible point (accuracy > 30 m) is shown as off-route with no ETA', () => {
  const e = engine();
  const v = e.update(row(500, T0, { eta_eligible: false, accuracy_m: 45 }), T0);
  assert.equal(v.on_route, false);
  assert.equal(e.jeeps(T0).length, 1);
  assert.equal(etaTo(e, 3, T0), undefined);
});

test('on-route → off-route → on-route restores the ETA and adds no speed sample', () => {
  const e = engine();
  e.update(row(500, T0), T0);
  e.update(row(500, T0 + 10_000, eastOf(500, 50)), T0 + 10_000);
  const v = e.update(row(600, T0 + 20_000), T0 + 20_000);
  assert.equal(v.on_route, true);
  assert.ok(etaTo(e, 3, T0 + 20_000) !== undefined);
  near(e.segmentSpeed(0, T0 + 20_000), DEFAULT, 0.01);
});

test('late point after an off-route point is still ignored', () => {
  const e = engine();
  e.update(row(500, T0, eastOf(500, 50)), T0);
  assert.equal(e.update(row(500, T0 - 5_000), T0 + 1_000), null);
});

test('stale after 60 s, hidden after 10 min', () => {
  const e = engine();
  e.update(row(500, T0), T0);
  assert.equal(e.jeeps(T0 + 61_000)[0].stale, true);
  assert.equal(e.etasForStop(3, T0 + 61_000)[0].stale, true);
  assert.equal(e.jeeps(T0 + 59_000)[0].stale, false);
  assert.equal(e.jeeps(T0 + 601_000).length, 0);
  assert.equal(e.etasForStop(3, T0 + 601_000).length, 0);
});

test('real phone (source http) stays live longer: stale after 30 min, hidden after 2 h', () => {
  const e = engine();
  e.update(row(500, T0, { source: 'http' }), T0);
  const at = (min) => T0 + min * 60_000;
  assert.equal(e.jeeps(at(5))[0].stale, false);
  assert.equal(e.jeeps(at(29))[0].stale, false);
  assert.equal(e.jeeps(at(31))[0].stale, true);
  assert.equal(e.etasForStop(3, at(31))[0].stale, true);
  assert.equal(e.jeeps(at(119)).length, 1);
  assert.equal(e.jeeps(at(121)).length, 0);
  assert.equal(e.jeeps(at(29))[0].hide_ms, 2 * 3_600_000);
  // simulator jeeps keep the short windows
  const f = engine();
  f.update(row(500, T0), T0);
  assert.equal(f.jeeps(at(2))[0].stale, true);
  assert.equal(f.jeeps(at(2))[0].hide_ms, 600_000);
});

test('etasForStop sorts by eta and rejects unknown stops', () => {
  const e = engine();
  e.update(row(500, T0), T0);
  e.update({ ...row(1500, T0), jeep_id: 102 }, T0);
  assert.deepEqual(e.etasForStop(3, T0).map((x) => x.jeep_id), [102, 101]);
  assert.throws(() => e.etasForStop(99, T0), /unknown stop/);
});

test('dwelling jeep (reported speed < 0.5 m/s) does not drag the segment speed down', () => {
  const e = engine();
  e.update(row(100, T0), T0);
  e.update(row(200, T0 + 10_000), T0 + 10_000); // seeds segment 0 at 10 m/s
  e.update(row(203, T0 + 20_000, { speed_mps: 0.1 }), T0 + 20_000); // stopped, GPS noise moved it 3 m
  e.update(row(205, T0 + 30_000, { speed_mps: 0 }), T0 + 30_000);
  near(e.segmentSpeed(0, T0 + 30_000), 10, 0.05);
  near(e.jeeps(T0 + 30_000)[0].route_m, 205, 0.5); // position still updates
});

test('SMS fallback jeep: stale after 150 s, hidden after 600 s, source exposed', () => {
  const e = engine();
  e.update(row(500, T0, { source: 'sms' }), T0);
  assert.equal(e.jeeps(T0)[0].source, 'sms');
  assert.equal(e.jeeps(T0 + 149_000)[0].stale, false);
  assert.equal(e.jeeps(T0 + 151_000)[0].stale, true);
  assert.equal(e.jeeps(T0 + 599_000).length, 1);
  assert.equal(e.jeeps(T0 + 601_000).length, 0);
});

test('an MQTT point after an SMS point goes back to the short windows', () => {
  const e = engine();
  e.update(row(500, T0, { source: 'sms' }), T0);
  e.update(row(600, T0 + 60_000), T0 + 60_000);
  assert.equal(e.jeeps(T0 + 119_000)[0].stale, false);
  assert.equal(e.jeeps(T0 + 121_000)[0].stale, true);
  assert.equal(e.jeeps(T0 + 121_000)[0].source, 'mqtt');
});

test('an SMS older than the live state is ignored', () => {
  const e = engine();
  e.update(row(600, T0 + 60_000), T0 + 60_000);
  assert.equal(e.update(row(300, T0, { source: 'sms' }), T0 + 61_000), null);
  assert.equal(e.jeeps(T0 + 61_000)[0].source, 'mqtt');
});

test('an on-route SMS point still gets an ETA', () => {
  const e = engine();
  e.update(row(500, T0, { source: 'sms' }), T0);
  near(etaTo(e, 3, T0), 380);
});
