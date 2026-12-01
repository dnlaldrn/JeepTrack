On the laptop (about 5 minutes)
1. Restart the server so it has the new code. Stop the old npm start first, then:
docker compose -f infra/docker-compose.yml --env-file .env up -d --wait
cd server
npm start
2. In a second terminal, open a tunnel so the phone can reach your laptop over mobile data: ngrok http 8080. It prints an https://….ngrok-free.app address. Copy it. It changes every time ngrok restarts.
3. Find the phone's password: open C:\Mobile Computing\jeeptrack\.env and copy the value after OWNTRACKS_PASSWORD=.
1On the iPhone

1. Install OwnTracks from the App Store.
2. In Safari, open https://<your ngrok address>/healthz. You should see {"ok":true}. If the page asks you to click through an ngrok warning, click through it. If it never loads, stop here and fix the tunnel first.
3. In OwnTracks, open Settings → Connection and set:
   - Mode: HTTP
   - URL: https://<your ngrok address>/api/owntracks
   - Authentication: on, User: phone, Password: the value from .env
4. In iOS Settings → OwnTracks → Location, choose Always, with Precise Location on. Turn Background App Refresh on, and turn Low Power Mode off.
5. In OwnTracks monitoring settings, choose Move mode. If it offers an interval and displacement, use the smallest values.
6. On the OwnTracks map screen, tap the report location button (the upload arrow). Then open http://localhost:8080/ on the laptop. Marker 201 should appear within a few seconds.

Test tonight
- Leave the phone still for 2–3 minutes and watch the marker. If it turns gray ("Nm ago") because OwnTracks stopped sending while stationary, tell me. I can lengthen the stale window for jeep 201. Tapping the report button before you present also fixes it.
- Test from mobile data with Wi-Fi off, since that's the real condition.
- If the marker never appears, the laptop's server terminal prints a log line whenever the password is wrong or a request is rejected. It's the quickest way to see what the phone is sending.

Plan B if it fails during the demo
- Run the simulator for moving jeeps: .venv/Scripts/python simulator/replay.py --jeeps 10 --interval 10 --minutes 30.
- Or fake the phone with the curl command in docs/real-phone.md.