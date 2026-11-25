# X-Sense SBS50 Local MQTT — Hubitat Integration

Local integration for the **X-Sense SBS50 base station** and the smoke / CO detectors paired to it. The base station publishes to an MQTT broker on your LAN (Hubitat's built-in broker works); these drivers subscribe to it. No X-Sense cloud account, external server or bridge is needed.

> **Status: early development (0.1.0), not yet in HPM.** Built from a real capture of an SBS50 with seven XP0A-MR smoke/CO alarms. Normal states are verified; what the base station sends during a real alarm, a self-test and a mute has not been captured yet (see [Known limitations](#known-limitations)).

> ⚠️ This does not replace the detectors' own sirens or X-Sense's app notifications. Don't rely on Hubitat as your only fire/CO alert.

## Features

**Base station device** (`X-Sense SBS50 Base Station`)
- Online/offline (`healthStatus`) and MQTT connection status (`mqttStatus`)
- IP address, Wi-Fi SSID and signal strength (`rssi`, dBm)
- Fire drill: `startFireDrill(smoke|co)`, `stopFireDrill()`, `setFireDrillDuration(30 sec … 5 min)`; `fireDrill`, `fireDrillTone`, `fireDrillDuration` attributes
- Security mode (read-only, as reported by the base station)
- Creates a child device for each detector automatically (can be turned off)

**Detector child devices** (`X-Sense Smoke and CO Alarm`)
- `smoke` (SmokeDetector) and `carbonMonoxide` (CarbonMonoxideDetector): `clear` / `detected` — usable in HSM and Rule Machine
- `carbonMonoxideLevel` (ppm)
- Battery: X-Sense only reports Normal/Low, so `battery` is 100 or 10 and `batteryStatus` holds the raw value
- `smokeFault`, `coFault`, `endOfLife`, `muted`, `healthStatus` (detector online/offline)
- `selfTest()` and `mute()` commands; `selfTest` result (`passed` / `problem`) with details in `selfTestDetails`

## Requirements

- An X-Sense SBS50 base station with local MQTT support enabled in the X-Sense app (detector support needs base station firmware 1.8.7 or later)
- An MQTT broker reachable from both the base station and the hub, e.g. Hubitat's built-in MQTT broker

## Install

1. **Drivers Code** → **+ New Driver** → paste [`xsense-sbs50-base-station-driver.groovy`](https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/home-page-updated-column-mskwi7/XSense/xsense-sbs50-base-station-driver.groovy) → **Save**
2. **Drivers Code** → **+ New Driver** → paste [`xsense-smoke-co-alarm-driver.groovy`](https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/home-page-updated-column-mskwi7/XSense/xsense-smoke-co-alarm-driver.groovy) → **Save**
3. **Devices** → **Add Device** → **Virtual** → name it (e.g. "X-Sense Base Station"), type **X-Sense SBS50 Base Station** → **Save**
4. In the device's **Preferences**, enter the broker IP (your hub's IP for the built-in broker), port (1883) and the broker's username/password → **Save Preferences**

The driver connects, the broker replays the base station's retained messages, and a child device appears for each detector. Rename them to match their rooms.

## Setting up the MQTT broker

1. Turn on Hubitat's built-in MQTT broker and set a username and password; the X-Sense base station only connected once the broker required them.
2. In the X-Sense app, point the base station's MQTT settings at the hub's IP, port 1883, with those credentials.
3. Keep the client ID short. A long client ID was rejected with **"Connection Refused: identifier rejected"**. The driver uses `hubxs<device id>` for its own connection.

## More than one base station

Each driver instance handles one base station. It uses the first one it sees, or the serial in **Base station serial** (for example `SBS5024B98F6F`). With two base stations, add a second base station device and set the serial in each.

## Known limitations

- What the base station sends while a detector is actually alarming hasn't been captured yet. The driver maps the advertised values (`Detected` / `Cleared`), but test with a real alarm or a fire drill before you rely on it.
- The format of self-test results and the reply to a mute command haven't been captured yet either. The driver reads the `problem` field and stores the rest as JSON in `selfTestDetails`.
- The security/alarm panel and panic button entities are empty on the tested firmware, so they're not supported.
- Detectors other than the XP0A-MR are untested. Any detector that publishes the same entity keys should work, but attributes it doesn't report stay empty.

## Troubleshooting

- **No child devices:** check `mqttStatus` is `connected`, then turn on debug logging and click **Refresh**. You should see `xsense/sbs50/...` and `homeassistant/...` messages.
- **Base station keeps going offline:** look at its `rssi`. One base station on a guest network at −83 dBm dropped offline repeatedly, so try moving it closer to the access point.
- **Commands do nothing:** commands need the base station's serial, which the driver learns from the first message it receives. Make sure `stationSerial` is set on the base station device.

## Support

No community thread yet. Open an issue at [bdwilson/hubitat](https://github.com/bdwilson/hubitat/issues).
