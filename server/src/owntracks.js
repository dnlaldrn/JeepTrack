import { timingSafeEqual } from 'node:crypto';
import { log } from './log.js';

const ETA_MAX_ACCURACY_M = 30;

class BadRequest extends Error {
  status = 400;
}

// OwnTracks JSON -> position row (same shape as ingest.toRow). null = a message type we ignore (lwt, transition, ...).
export function ownTracksRow(msg, jeepId) {
  if (msg === null || typeof msg !== 'object' || Array.isArray(msg)) throw new BadRequest('body must be a JSON object');
  if (msg._type !== 'location') return null;
  const { lat, lon, tst } = msg;
  if (!Number.isFinite(lat) || Math.abs(lat) > 90) throw new BadRequest('bad lat');
  if (!Number.isFinite(lon) || Math.abs(lon) > 180) throw new BadRequest('bad lon');
  if (!Number.isInteger(tst) || tst <= 0) throw new BadRequest('bad tst');
  const num = (v) => (Number.isFinite(v) && v >= 0 ? v : 0);
  return {
    jeep_id: jeepId,
    seq: tst, // one fix per second at most, so unix seconds is unique per jeep and de-duplicates OwnTracks retries
    ts: new Date(tst * 1000),
    lat,
    lon,
    speed_mps: num(msg.vel) / 3.6, // OwnTracks reports km/h
    heading_deg: num(msg.cog),
    accuracy_m: num(msg.acc),
    source: 'http',
  };
}

function passwordOk(header, password) {
  const m = /^Basic (.+)$/.exec(header ?? '');
  if (!m) return false;
  const decoded = Buffer.from(m[1], 'base64').toString('utf8');
  const given = Buffer.from(decoded.slice(decoded.indexOf(':') + 1));
  const want = Buffer.from(password);
  return given.length === want.length && timingSafeEqual(given, want);
}

// Express handler for OwnTracks HTTP mode. insert(rows) resolves to the rows that were new (see db.insertPositions).
export function ownTracksHandler({ password, jeepId, insert, emit }) {
  return async (req, res) => {
    if (!passwordOk(req.headers?.authorization, password)) {
      log('owntracks_reject', { reason: 'auth' });
      return res.status(401).json({ error: 'unauthorized' });
    }
    try {
      const row = ownTracksRow(req.body, jeepId);
      if (row) {
        const [fresh] = await insert([row]);
        if (fresh) emit({ ...fresh, eta_eligible: fresh.accuracy_m <= ETA_MAX_ACCURACY_M });
      }
      return res.status(200).json([]);
    } catch (e) {
      if (e.status === 400) {
        log('owntracks_reject', { reason: e.message });
        return res.status(400).json({ error: e.message });
      }
      log('owntracks_error', { message: e.message });
      return res.status(500).json({ error: 'server error' });
    }
  };
}
