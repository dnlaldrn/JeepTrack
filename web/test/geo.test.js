import { test } from 'node:test';
import assert from 'node:assert/strict';
import { nearestStop, haversineM } from '../geo.js';

const stops = [
  { id: 1, lat: 13.7843, lon: 121.0743 },
  { id: 2, lat: 13.7870, lon: 121.0690 },
  { id: 3, lat: 13.7896, lon: 121.0627 },
];

test('nearestStop picks the closest stop', () => {
  assert.equal(nearestStop(stops, 13.7868, 121.0695).id, 2);
  assert.equal(nearestStop(stops, 13.79, 121.06).id, 3);
});

test('haversine ~111 m per 0.001° latitude', () => {
  const d = haversineM(13.7, 121, 13.701, 121);
  assert.ok(Math.abs(d - 111.2) < 0.5, String(d));
});

test('fixToOwnTracks converts a browser fix (m/s → km/h, null heading/speed → 0)', async () => {
  const { fixToOwnTracks } = await import('../geo.js');
  const moving = fixToOwnTracks({ latitude: 13.77, longitude: 121.06, accuracy: 25.4, speed: 10, heading: 90 }, 1_794_000_000_999);
  assert.deepEqual(moving, { _type: 'location', lat: 13.77, lon: 121.06, tst: 1_794_000_000, acc: 25.4, vel: 36, cog: 90 });
  const still = fixToOwnTracks({ latitude: 13.77, longitude: 121.06, accuracy: 80, speed: null, heading: NaN }, 1_794_000_001_000);
  assert.equal(still.vel, 0);
  assert.equal(still.cog, 0);
  assert.equal(still.tst, 1_794_000_001);
});
