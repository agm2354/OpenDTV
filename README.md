# OpenDTV

**A lightweight Android network TV server for GMA Now / PT275 ISDB-T USB dongles.**

This fork uses an Android device and one or more USB tuners to provide live TV streams and an XMLTV program guide to clients on your local network. The app opens to a server control screen; it does not expose the inherited local video player or Android TV input. Channel scanning remains available to set up the server.

## Network TV Server

After scanning channels, enable the server in the app. The web dashboard shows tuner health, active streams, saved channels, scan progress, and a searchable channel list. It has a **Scan channels now** button and recurring full scans scheduled weekly (choose a weekday) or monthly (choose a day) at local device time. If a selected monthly date does not exist, the scan runs on that month's last day. Scheduled scans run only while the server is running and an idle tuner is available. The app also supports automatic server startup when opened and serves:

- `http://<device-IP>:9981/` — status page, channel list, tuner availability, and signal messages
- `http://<device-IP>:9981/playlist.m3u` — playlist for VLC and other M3U clients
- `http://<device-IP>:9981/epg.xml` — XMLTV guide from scanned and currently received EPG data
- `/stream/<service-id>/<frequency-khz>.ts` — live MPEG-TS over HTTP

Viewers watching channels on the same multiplex share one tuner; channels on different frequencies need separate tuners. A scan takes several minutes and uses one idle tuner; other tuners can continue streaming. The server reports when a tuner is unavailable or a channel has weak/no signal, and it retries after a USB tuner reconnects. Android requires USB permission for each tuner.

This is a simple HTTP/M3U/XMLTV server, **not** Tvheadend's HTSP protocol or admin interface. It has no authentication or encryption; use it only on a trusted local network. The detailed fork-specific setup and limitations are in [`opendtv/README.md`](opendtv/README.md).

> **Fork note:** The inherited sections below document features from the upstream OpenDTV app. They are not exposed in this server-focused fork unless stated above.

![Platform](https://img.shields.io/badge/platform-Android%205.0%2B-green)
![Min SDK](https://img.shields.io/badge/minSdk-21-blue)
![License](https://img.shields.io/badge/license-MIT-lightgrey)
![Release](https://img.shields.io/github/v/release/OWNER/REPO)

<!-- Add screenshots here: main screen, channel list, EWBS banner, Analyzer -->

---

## Compatible Hardware

| Device | USB ID | Status |
|---|---|---|
| Mygica PadTV PT275 | `048d:275a` | Supported (confirmed on hardware) |
| GMA Now Dongle | `048d:275a` | Supported |
| IT9175 Tuner (ITE/Afatech) | `048d:275a` | Supported |
| ABS-CBN TV Plus GO (Tolka, IT9308) | `048d:9308` | Supported, **needs testing** |

> The PT275, GMA Now and IT9175 dongles share the same chip family and driver. The ABS-CBN TV Plus GO (IT9308) uses its own driver path and has not been widely tested yet, so please report your results (see [Contributing](#contributing)). More ISDB-T dongles may be added over time.

Your Android device must support **USB Host (OTG)**.

---

## Inherited upstream features (not exposed in this server fork)

### Viewing
- Live ISDB-T TV playback (ExoPlayer / Media3) with fast channel start
- Hardware decoding via MediaCodec, with an **FFmpeg software fallback** for formats your device cannot decode
- Channel list with **virtual channel numbers**, station logos, and **favorites**
- **Auto Scan** (quick list or full UHF sweep, 473.143 to 695.143 MHz) and **Manual Scan** (MHz, kHz, or UHF channel number)
- **Electronic Program Guide (EPG)** from broadcast EIT data
- **Audio track and language selection**. When no language is chosen, the best track is picked automatically (AAC is preferred over MP2)
- **Closed captions** (ARIB), as a simple text line or styled, broadcast-layout captions
- **Channel recording** to a transport stream file
- Portrait and landscape layouts for phones and tablets, plus a TV layout

### EWBS (Emergency Warning Broadcast System)
OpenDTV detects emergency signalling in the broadcast and warns you on screen and with an alarm tone.

- **Detection sources:** the emergency start-up flag (TMCC / IIP), the PMT emergency information descriptor (`0xFC`), and BML event messages
- **Multi-country profiles** in **Settings > EWBS**:

| Country | Code | Area codes | Default language |
|---|---|---|---|
| Philippines | `PHL` (`50 48 4C`) | 17 regions (PSGC) | Tagalog |
| Brazil | `BRA` (`42 52 41`) | 27 states (IBGE) | Português |
| Peru | `PER` (`50 45 52`) | 25 departments (UBIGEO) | Español |
| Japan | `JPN` (`4A 50 4E`) | 47 prefectures (JIS X 0401) | 日本語 |

- **Location / Area code:** choose your area from a *code - area* list, pick *All areas / nationwide*, or enter a custom 12-bit hex code. Alerts for other areas are shown differently and do not sound the alarm.
- **Message languages:** English, Tagalog, Português, 日本語, Español (Auto uses the country's language)
- **Event types:** earthquake, tsunami, typhoon / severe weather, flood, volcanic eruption, and test / maintenance
- **Signal level:** level 1 = emergency / mandatory alert, level 0 = test / non-urgent
- **On-screen banner** with event type, level, affected areas, and a short safety instruction:
  - Red = emergency for your area
  - Blue = test signal (drills)
  - Amber = alert for another area, or "EWBS was signalled" after it ends (so finished recordings still show it)
- **Emergency tone:** alternating 640 Hz / 1024 Hz alarm. Loops during a real alert, one quiet pass for tests. Tap the banner to mute the current alert, or turn the tone off in Settings > EWBS. The tone never changes your system volume.
- **Analyzer EWBS tab** with the decoded report and a timestamped event log

> EWBS area matching uses each country's national 2-digit code. If your broadcaster uses a different numbering, use **Custom code** in Location / Area. The event type is read from the reserved bits after `signal_level` in the `0xFC` descriptor, so reports from real broadcasts are very welcome.

### Data Broadcast (BML)
- Full ARIB data broadcast display over the video, with built-in BML sounds and fonts
- On-screen remote panel in portrait; D-pad, number, and colour-key support in landscape
- Keyboard and TV remote control support (see [Controls](#controls))

### Android TV / TV Boxes
- Registers an **OpenDTV ISDB-T TV input** for the system *Live Channels* app (Android 9+ / API 28+)
- Channel scan writes channels and EPG data to the TV provider

### Analyzer and Developer Tools
- Signal strength and quality bars with dBm readout
- Transport stream analyzer: PAT / PMT / SDT / NIT / EIT / TDT-TOT, PID statistics, CC / TEI / sync-loss counters
- DSM-CC data carousel inspector
- Open a `.ts` capture file to test and develop without a dongle
- USB probe diagnostic screen

---

## Getting Started

### Requirements
- Android 5.0 (API 21) or newer
- A device with USB Host (OTG) support and an OTG cable or adapter
- A compatible ISDB-T dongle (see above)
- An ISDB-T antenna and signal coverage in your area
- Recommended: a recent Android System WebView (for BML and styled captions)

### Installation
1. Download the latest APK from the [Releases](../../releases) page.
2. Plug the dongle into your device with an OTG adapter.
3. Open OpenDTV and allow the USB permission prompt.
4. Choose **Scan channels** to populate the channel list and EPG.
5. Start the server from the launcher. Optionally enable **Start server automatically when OpenDTV opens**.
6. On another device on the same trusted network, open the status page at the address shown in the app, or add its M3U playlist to a TV client.

Viewers on different channels on the same multiplex can share one tuner. Each distinct frequency needs its own tuner. EPG times are based on broadcast data; rescan channels periodically to refresh the saved guide.

---

## Upstream app controls (not used by the server interface)

Data broadcast controls (landscape):

| Action | Remote | Keyboard |
|---|---|---|
| Show / hide data broadcast | DATA key (or TEXT key) | F5 |
| Move | D-pad | Arrow keys or W A S D |
| Select | OK / Enter | Enter / numpad Enter |
| Back | BACK | F6 or Backspace |
| Colour keys | Red / Green / Yellow / Blue | F1 / F2 / F3 / F4 |
| Numbers | 0-9 | 0-9 and numpad 0-9 |
| Close | DATA again | F5 or Esc |

In portrait, use the floating remote button (bottom right) to open the on-screen remote panel.

---

## Building from Source

Open `opendtv/` in Android Studio and let Gradle sync, then run on a device with USB host support. The GitHub Actions workflow builds a debug APK on pushes to `main` or manual dispatch.

Pure Java transport-stream, multiplex routing, and scan-schedule tests can run without Android:

```
cd opendtv
javac -d out app/src/main/java/ph/opendtv/server/ScanSchedule.java tools/ScanScheduleSelfTest.java
java -cp out ScanScheduleSelfTest
```

See `opendtv/README.md` for the transport-stream and multiplex-router test commands.

---

## Project Structure

```
ph.opendtv.server   HTTP server, tuner discovery, multiplex sharing, M3U/XMLTV, scan schedule, dashboard
ph.opendtv          Server launcher and channel-scan utility
ph.opendtv.source   Tuner and transport-stream sources
ph.opendtv.ts       Transport-stream demux, service filters, EPG and models
tools               Host-runnable transport-stream, router, and schedule tests
```

---

## Known Limitations

- **No descrambling.** No B-CAS code is included or planned, so encrypted services will not play.
- Virtual channel numbers come from the NIT `remote_control_key_id`. This is a heuristic and may need adjusting for the local channel plan.
- Broadcast times are shown as received. ARIB specifies JST (UTC+9), but local broadcasters may differ.
- Not ported from the vendor library: ALPU authentication, crystal indexes other than 0/1, and EEPROM-configured variants.
- Tuner support has been confirmed on a real PT275. The IT9308 and other listed dongles may behave differently.
- The web server does not implement Tvheadend's HTSP protocol, recording, authentication, or encryption. Use it only on a trusted local network.

---

## Contributing

Contributions are welcome. Bug reports, new dongle support, channel logos, translations, and pull requests all help.

When reporting a tuner issue, please include the full report from the **USB Probe** screen and, if possible, a short `.ts` capture. For EWBS issues, include the Analyzer **EWBS** tab report and your country / area settings.

1. Fork the repo
2. Create a feature branch (`git checkout -b feature/my-feature`)
3. Commit your changes
4. Open a pull request

---

## Credits and Licenses

- **web-bml** by [otya128](https://github.com/otya128/web-bml) (MIT): BML data broadcast engine
- **aribb24.js**: ARIB caption rendering
- **NextLib** by [anilbeesetti](https://github.com/anilbeesetti/nextlib) (GPL-3.0): FFmpeg decoders for Media3
- **AndroidX Media3 / ExoPlayer** (Apache-2.0)
- **Kosugi / Kosugi Maru** fonts: BML fonts
- Other libraries: fflate, crc-32, fast-xml-parser, css (see the in-app *Open source licenses* screen)

OpenDTV's own code is released under the **MIT License**. See [`LICENSE`](LICENSE).

> **Note:** The app bundles NextLib (GPL-3.0) for FFmpeg decoding, which may affect how compiled builds can be redistributed. Review the licenses of all bundled components before distributing.
>
> OpenDTV contains no code or data from the vendor drivers (libpt275aDrv, GMA Now, Pad TV). The tuner logic was written from analysis of observable behavior.

---

## Disclaimer

OpenDTV is an independent project and is not affiliated with or endorsed by Mygica, Geniatech, GMA Network Inc., ABS-CBN, ITE Tech, or any broadcaster. All trademarks and station logos belong to their respective owners. EWBS alerts in this app are an aid only and must not be relied on as your only source of emergency information. Make sure you comply with the laws and broadcast regulations in your country.
