import { test } from 'node:test';
import assert from 'node:assert/strict';
import { encode, smsEncode } from '../../protocol/js/index.js';
import { smsIngestHandler } from '../src/sms.js';

const KEY = Buffer.alloc(32, 7);
const OTHER_KEY = Buffer.alloc(32, 9);
const ENDPOINT_KEY = 'endpoint-secret';
const NOW = 1_794_000_000_000;
const REPORT = {
  version: 1, jeep_id: 101, seq: 5, ts: NOW / 1000 - 10,
  lat_e7: 137633000, lon_e7: 1210650000, speed_cms: 500, heading_cdeg: 9000, accuracy_dm: 100, flags: 2,
};
const text = smsEncode(REPORT, KEY);

function setup({ insertResult, insertThrows } = {}) {
  const stored = [];
  const emitted = [];
  const handler = smsIngestHandler({
    key: ENDPOINT_KEY,
    loadKeys: async () => new Map([[101, KEY]]),
    insert: async (rows) => {
      if (insertThrows) throw new Error('db down');
      stored.push(...rows);
      return insertResult ?? rows;
    },
    emit: (row) => emitted.push(row),
    now: () => NOW,
  });
  const call = async (body, key = ENDPOINT_KEY) => {
    const out = {};
    const res = { status(n) { out.status = n; return this; }, json(x) { out.body = x; return this; } };
    await handler({ query: key === null ? {} : { key }, body }, res); // null = no ?key= at all
    return out;
  };
  return { stored, emitted, call };
}
const sms = (t) => ({ from: '+639170000000', text: t, sentStamp: NOW });

test('valid SMS is stored and emitted', async () => {
  const { stored, emitted, call } = setup();
  assert.deepEqual(await call(sms(text)), { status: 200, body: { ok: true, stored: 1 } });
  assert.equal(stored.length, 1);
  assert.equal(stored[0].jeep_id, 101);
  assert.equal(stored[0].seq, 5);
  assert.equal(stored[0].source, 'sms');
  assert.equal(emitted.length, 1);
  assert.equal(emitted[0].eta_eligible, true);
});

test('text padded with whitespace is accepted', async () => {
  const { stored, call } = setup();
  assert.deepEqual(await call(sms(` ${text}\n`)), { status: 200, body: { ok: true, stored: 1 } });
  assert.equal(stored.length, 1);
});

test('the same SMS delivered twice is stored once', async () => {
  const first = setup();
  await first.call(sms(text));
  const dup = setup({ insertResult: [] }); // the DB reports (jeep_id, seq) already present
  assert.deepEqual(await dup.call(sms(text)), { status: 200, body: { ok: true, stored: 0 } });
  assert.equal(dup.emitted.length, 0);
});

test('wrong or missing key gives 401 and stores nothing', async () => {
  const { stored, call } = setup();
  assert.equal((await call(sms(text), 'nope')).status, 401);
  assert.equal((await call(sms(text), null)).status, 401);
  assert.equal(stored.length, 0);
});

test('forged or malformed SMS is rejected with 200 and a reason, and stores nothing', async () => {
  const bytes = encode(REPORT);
  const corrupt = Buffer.from(bytes);
  corrupt[26] ^= 1;
  const cases = {
    prefix: 'hello',
    format: 'JT1:bad',
    crc: `JT1:${corrupt.toString('base64url')}:${text.split(':')[2]}`,
    hmac: smsEncode(REPORT, OTHER_KEY),
    unknown_jeep: smsEncode({ ...REPORT, jeep_id: 999 }, KEY),
  };
  for (const [reason, t] of Object.entries(cases)) {
    const { stored, emitted, call } = setup();
    assert.deepEqual(await call(sms(t)), { status: 200, body: { ok: false, reason } }, reason);
    assert.equal(stored.length, 0, reason);
    assert.equal(emitted.length, 0, reason);
  }
});

test('timestamp window: 900 s old is accepted, 901 s old and 121 s ahead are rejected', async () => {
  const at = (offsetS) => smsEncode({ ...REPORT, ts: NOW / 1000 + offsetS }, KEY);
  const ok = setup();
  assert.equal((await ok.call(sms(at(-900)))).body.ok, true);
  for (const offset of [-901, 121]) {
    const { stored, call } = setup();
    assert.deepEqual(await call(sms(at(offset))), { status: 200, body: { ok: false, reason: 'window' } });
    assert.equal(stored.length, 0);
  }
});

test('bad bodies give 400', async () => {
  const { stored, call } = setup();
  for (const body of [null, [], 'text', {}, { text: 42 }, { text: 'x'.repeat(201) }]) {
    assert.equal((await call(body)).status, 400, JSON.stringify(body)?.slice(0, 30));
  }
  assert.equal(stored.length, 0);
});

test('a database failure gives 500 so the forwarder retries', async () => {
  const { call } = setup({ insertThrows: true });
  assert.equal((await call(sms(text))).status, 500);
});

test('responses never contain the endpoint key', async () => {
  const { call } = setup();
  const out = await call(sms('JT1:bad'));
  assert.ok(!JSON.stringify(out).includes(ENDPOINT_KEY));
});
