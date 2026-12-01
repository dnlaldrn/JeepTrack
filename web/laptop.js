import { fixToOwnTracks } from './geo.js';

const $ = (id) => document.getElementById(id);
const SEND_EVERY_MS = 10_000;
let last = null; // latest GeolocationCoordinates
let timer = null;
$('pw').value = localStorage.getItem('jt-pw') ?? '';

async function send() {
  if (!last) return;
  try {
    const res = await fetch('/api/owntracks', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Basic ${btoa(`laptop:${$('pw').value}`)}` },
      body: JSON.stringify(fixToOwnTracks(last, Date.now())),
    });
    $('sent').textContent = res.ok ? new Date().toLocaleTimeString() : `failed (HTTP ${res.status}${res.status === 401 ? ', wrong password' : ''})`;
  } catch {
    $('sent').textContent = 'failed (server not reachable)';
  }
}

$('go').addEventListener('click', () => {
  if (!navigator.geolocation) { $('status').textContent = 'This browser has no location support.'; return; }
  localStorage.setItem('jt-pw', $('pw').value);
  $('status').textContent = 'Waiting for a location fix…';
  navigator.geolocation.watchPosition(
    (p) => {
      last = p.coords;
      $('status').textContent = 'Sending.';
      $('pos').textContent = `${last.latitude.toFixed(6)}, ${last.longitude.toFixed(6)}`;
      $('acc').textContent = `±${Math.round(last.accuracy)} m`;
      if (!timer) { send(); timer = setInterval(send, SEND_EVERY_MS); } // a still device gets no new fixes, so resend the latest
    },
    (e) => { $('status').textContent = e.code === 1 ? 'Location permission denied. Allow it in the browser and in Windows Settings → Privacy → Location.' : `Location error: ${e.message}`; },
    { enableHighAccuracy: true, maximumAge: 0 },
  );
  navigator.wakeLock?.request('screen').catch(() => {}); // keep the screen awake so the tab isn't throttled
});
