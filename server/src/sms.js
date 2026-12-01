import { timingSafeEqual } from 'node:crypto';
import { ProtocolError, smsDecode } from '../../protocol/js/index.js';
import { toRow } from './ingest.js';
import { log } from './log.js';

const ETA_MAX_ACCURACY_M = 30;
const MAX_AGE_S = 900; // protocol/SPEC.md: reject an SMS older than 15 min...
const MAX_FUTURE_S = 120; // ...or more than 2 min ahead
const MAX_TEXT_CHARS = 200;

class BadRequest extends Error {
  status = 400;
}

// Active jeeps' SMS HMAC keys, by jeep id. The fleet is small, so one query per SMS is fine.
export async function loadSmsKeys(pool) {
  const { rows } = await pool.query('SELECT id, sms_key FROM jeepneys WHERE active');
  return new Map(rows.map((r) => [r.id, r.sms_key]));
}

function keyOk(given, want) {
  if (typeof given !== 'string') return false;
  const a = Buffer.from(given);
  const b = Buffer.from(want);
  return a.length === b.length && timingSafeEqual(a, b);
}

// Express handler for the gateway phone's webhook. insert(rows) resolves to the rows that were new (see db.insertPositions).
// Permanent rejections answer 200 so the forwarder app does not retry a forged or stale message; only a DB failure answers 500.
export function smsIngestHandler({ key, loadKeys, insert, emit, now = Date.now }) {
  return async (req, res) => {
    if (!keyOk(req.query?.key, key)) {
      log('sms_reject', { reason: 'auth' });
      return res.status(401).json({ error: 'unauthorized' });
    }
    try {
      const body = req.body;
      if (body === null || typeof body !== 'object' || Array.isArray(body)) throw new BadRequest('body must be a JSON object');
      if (typeof body.text !== 'string' || body.text.length > MAX_TEXT_CHARS) throw new BadRequest('bad text');
      const keys = await loadKeys();
      let report;
      try {
        report = smsDecode(body.text.trim(), (id) => keys.get(id));
      } catch (e) {
        if (!(e instanceof ProtocolError)) throw e;
        log('sms_reject', { reason: e.code });
        return res.status(200).json({ ok: false, reason: e.code });
      }
      const ageS = now() / 1000 - report.ts;
      if (ageS > MAX_AGE_S || ageS < -MAX_FUTURE_S) {
        log('sms_reject', { reason: 'window', jeep_id: report.jeep_id, age_s: Math.round(ageS) });
        return res.status(200).json({ ok: false, reason: 'window' });
      }
      const fresh = await insert([toRow(report, 'sms')]);
      if (fresh[0]) {
        emit({ ...fresh[0], eta_eligible: fresh[0].accuracy_m <= ETA_MAX_ACCURACY_M });
        log('sms_stored', { jeep_id: report.jeep_id, seq: report.seq, delay_s: Math.round(ageS) });
      }
      return res.status(200).json({ ok: true, stored: fresh.length });
    } catch (e) {
      if (e.status === 400) {
        log('sms_reject', { reason: e.message });
        return res.status(400).json({ error: e.message });
      }
      log('sms_error', { message: e.message });
      return res.status(500).json({ error: 'server error' });
    }
  };
}
