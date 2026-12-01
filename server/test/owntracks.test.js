import { test } from 'node:test';
import assert from 'node:assert/strict';
import { ownTracksHandler } from '../src/owntracks.js';

const PASSWORD = 'secret-pw';
const auth = (pw) => ({ authorization: `Basic ${Buffer.from(`phone:${pw}`).toString('base64')}` });
const LOC = { _type: 'location', lat: 13.7633, lon: 121.065, tst: 1794000000, acc: 12, vel: 36, cog: 90 };

function setup({ insertResult, insertThrows } = {}) {
  const stored = [];
  const emitted = [];
  const handler = ownTracksHandler({
    password: PASSWORD,
    jeepId: 201,
    insert: async (rows) => {
      if (insertThrows) throw new Error('db down');
      stored.push(...rows);
      return insertResult ?? rows;
    },
    emit: (row) => emitted.push(row),
  });
  const call = async (body, headers = auth(PASSWORD)) => {
    const out = {};
    const res = { status(n) { out.status = n; return this; }, json(x) { out.body = x; return this; } };
    await handler({ headers, body }, res);
    return out;
  };
  return { stored, emitted, call };
}

test('valid location is stored, emitted and answers 200 []', async () => {
  const { stored, emitted, call } = setup();
  assert.deepEqual(await call(LOC), { status: 200, body: [] });
  assert.equal(stored.length, 1);
  const r = stored[0];
  assert.equal(r.jeep_id, 201);
  assert.equal(r.seq, 1794000000);
  assert.equal(r.ts.getTime(), 1794000000_000);
  assert.equal(r.lat, 13.7633);
  assert.equal(r.lon, 121.065);
  assert.equal(r.speed_mps, 10);
  assert.equal(r.heading_deg, 90);
  assert.equal(r.accuracy_m, 12);
  assert.equal(r.source, 'http');
  assert.equal(emitted.length, 1);
  assert.equal(emitted[0].eta_eligible, true);
});

test('acc 45 is emitted with eta_eligible false', async () => {
  const { emitted, call } = setup();
  await call({ ...LOC, acc: 45 });
  assert.equal(emitted[0].eta_eligible, false);
});

test('missing acc, vel and cog are still accepted (default 0)', async () => {
  const { stored, call } = setup();
  const { _type, lat, lon, tst } = LOC;
  assert.equal((await call({ _type, lat, lon, tst })).status, 200);
  assert.equal(stored[0].speed_mps, 0);
  assert.equal(stored[0].heading_deg, 0);
  assert.equal(stored[0].accuracy_m, 0);
});

test('non-location types answer 200 [] and store nothing', async () => {
  const { stored, emitted, call } = setup();
  for (const _type of ['lwt', 'transition', 'waypoint', 'card']) {
    assert.deepEqual(await call({ ...LOC, _type }), { status: 200, body: [] });
  }
  assert.equal(stored.length + emitted.length, 0);
});

test('wrong password, wrong user-less header and missing header answer 401 and store nothing', async () => {
  const { stored, call } = setup();
  assert.equal((await call(LOC, auth('nope'))).status, 401);
  assert.equal((await call(LOC, auth(`${PASSWORD}x`))).status, 401);
  assert.equal((await call(LOC, {})).status, 401);
  assert.equal((await call(LOC, { authorization: 'Bearer abc' })).status, 401);
  assert.equal(stored.length, 0);
});

test('invalid lat, lon or tst answer 400 and store nothing', async () => {
  const { stored, call } = setup();
  assert.equal((await call({ ...LOC, lat: 91 })).status, 400);
  assert.equal((await call({ ...LOC, lon: 'x' })).status, 400);
  assert.equal((await call({ ...LOC, lon: -181 })).status, 400);
  const { tst, ...noTst } = LOC;
  assert.equal((await call(noTst)).status, 400);
  assert.equal((await call(undefined)).status, 400);
  assert.equal(stored.length, 0);
});

test('duplicate fix (insert returns []) answers 200 [] and is not emitted', async () => {
  const { emitted, call } = setup({ insertResult: [] });
  assert.deepEqual(await call(LOC), { status: 200, body: [] });
  assert.equal(emitted.length, 0);
});

test('database failure answers 500 so OwnTracks keeps and retries the fix', async () => {
  const { call } = setup({ insertThrows: true });
  assert.equal((await call(LOC)).status, 500);
});
