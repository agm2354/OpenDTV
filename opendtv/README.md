# OpenDTV: ISDB-T network TV server for the IT9175-based dongle (Pad TV / GMA Now, 048d:275a)

Android USB tuner server for LAN TV clients. The launcher is a simple server control screen; the channel scanner is
available separately and does not show or start the local video player.

## Network TV server

Enable the server from the launcher or turn on **Start server automatically when OpenDTV opens**. The web dashboard at `/` shows server health, detected tuners and their current activity, active stream and saved-channel counts, scan progress, and the channel list. Use the channel filter to find a station, then open its stream link or use one of the client links. The dashboard also supports manual scans and recurring full scans set to **weekly** (choose a weekday) or **monthly** (choose a day of the month), at a local device time. Monthly scans scheduled for a day that does not exist in a given month run on that month's last day. Scans run only while the server is running and an idle tuner is available.

The server provides:

- `http://<device-IP>:9981/` — status page, channel list, tuner availability, and signal errors
- `http://<device-IP>:9981/playlist.m3u` — scanned channels for VLC and other M3U clients
- `http://<device-IP>:9981/epg.xml` — XMLTV guide from the latest scan, refreshed with events currently being received
- `/stream/<service-id>/<frequency-khz>.ts` — MPEG transport stream for each channel

Run a channel scan before connecting a client. A full-band scan takes several minutes and reserves one idle tuner; streams on other tuners can continue. The scanner observes each locked frequency for 10 seconds to allow later service information to arrive. Viewers requesting channels on the same frequency (multiplex) share one GMA Now/PT275 tuner; different frequencies require separate tuners. Scanned channel and guide data are saved after a successful scan; an interrupted or empty scan does not replace the saved lineup. An active stream waits for a tuner to reconnect after USB removal.
When no tuner is attached, the status page says so; a weak/no-signal tune is reported rather than silently treated
as a working stream. Android still requires the USB permission prompt for each dongle.

This is a lightweight HTTP/M3U/XMLTV server, not Tvheadend's HTSP protocol or admin interface. Tvheadend-inspired dashboard features are limited to live tuner/stream status, channel search, scan controls, and recurring scan scheduling. The server has no
authentication or encryption; use it only on a trusted local network. The app launcher is server-focused; local
video playback is not shown or started.

## Build

Open this folder in Android Studio and let it sync (it creates the Gradle wrapper). If it suggests newer
AGP / Media3 versions, accept them. Run on a phone with USB host (OTG) support.

## Update (hardware confirmed)

The tuner locks and plays on a real PT275. Changes after the first hardware test:
- USB TS reads now use 24 queued `UsbRequest` transfers (16 KiB each) plus a separate consumer thread; the old
  one-at-a-time blocking `bulkTransfer` lost packets (audio timestamp discontinuities in logcat, choppy video).
  The signal line shows `USB drop N` if the consumer ever falls behind (should stay absent).
- Signal Strength / Quality bars, dBm, polled once a second off the UI thread.
- **Scan** (quick list from the vendor app, or full 473.143 to 695.143 MHz (every 6 MHz)) and **Manual** tune (MHz, kHz or UHF
  channel number); found multiplexes are saved and listed in the new spinner.

## What works now

| Part | State |
|---|---|
| TS demux and PAT/PMT/SDT/NIT/EIT/TDT-TOT parser | Done and tested (`tools/TsSelfTest.java`) |
| Single-service MPEG-TS filter | Done and tested |
| M3U, XMLTV and MPEG-TS HTTP server | Added in this fork; test with attached hardware |
| Multiple active viewer sessions | One tuner shared by viewers on the same multiplex; one tuner per distinct active frequency |
| IT9175 init, tuning, lock and signal registers | Ported and diff-tested against vendor-library traces; hardware behavior depends on the connected device |

The app's launcher and user interface focus on server control. The inherited local player, Android TV input,
analyzer, and datacast screens are not registered or exposed by this fork.

## Test the library on a PC (no Android needed)

```
javac -d out $(find app/src/main/java/ph/opendtv/ts -name '*.java' ! -name 'RecordingPacketSink.java') \
      app/src/main/java/ph/opendtv/source/{TsSource,SignalStatus,FileTsSource}.java tools/TsSelfTest.java
java -cp out TsSelfTest
```

The multiplex packet router can also be tested without Android:

```
javac -d out app/src/main/java/ph/opendtv/ts/PacketSink.java \
      app/src/main/java/ph/opendtv/server/MultiplexPacketRouter.java tools/MultiplexRouterSelfTest.java
java -cp out ph.opendtv.server.MultiplexRouterSelfTest
```

Weekly/monthly recurrence rules can be tested without Android:

```
javac -d out app/src/main/java/ph/opendtv/server/ScanSchedule.java tools/ScanScheduleSelfTest.java
java -cp out ScanScheduleSelfTest
```

## Notes and known limits

- **Virtual Number** = `remote_control_key_id` from the NIT (TS information descriptor). When a multiplex has
  several TV services, `.N` is appended in service_id order. This is a heuristic; adjust to the NTC channel plan.
- **Times** (EPG, clock) are shown as broadcast. ARIB specifies JST (UTC+9); Philippine broadcasters may differ.
- No descrambling and no B-CAS code is included or planned.
- XMLTV is built from EPG captured during the most recent channel scan, plus events currently received from active tuner frequencies.
- Scanned EPG is a snapshot from broadcast data, not a continuously refreshed all-day cache; rescan channels to refresh it.

## Layout of the code

```
ph.opendtv.ts       pure Java: TsDemux, SectionAssembler, ServiceFilter, TsPipe, models
ph.opendtv.source   TsSource, FileTsSource (pure Java), UsbTunerSource (Android)
ph.opendtv.player   inherited local player module (not exposed by this fork)
ph.opendtv.server   NetworkTvServerService: HTTP, tuner discovery, multiplex sharing, M3U/XMLTV, stream allocation
ph.opendtv          ServerActivity control UI and MainActivity channel-scan utility
```
