# OpenGarage MQTT

Hubitat driver for [OpenGarage](https://opengarage.io) garage door controllers
running the stock firmware. Door changes arrive over MQTT within a few seconds
instead of waiting for the next poll, and the HTTP API takes over if MQTT is down.
Everything stays on your LAN.

Based on [thebearmay's polling OpenGarage driver](https://github.com/thebearmay/hubitat/blob/main/openGarage.groovy)
(Apache 2.0). MQTT behavior was checked against the firmware 1.2.7 source.

> **Status:** 0.1.2, early testing. HTTP mode has run on a real hub; MQTT has not yet.
> Stay within sight of the door while you try it.

## Install

1. **Get a broker.** Hubitat 2.4.4 and later can run one on the hub: add the
   built-in **MQTT Export Integration** app, enable its built-in broker, and note
   the IP address, port, username and password. An external broker such as
   Mosquitto works too.
2. **On each OpenGarage**, open **Options → Integration → Enable MQTT**. Enter the
   broker details and an **MQTT topic that is different for each door**, such as
   `garage-left` and `garage-right`.
3. **On Hubitat**, go to **Drivers Code → New Driver**, paste
   https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/claude/dazzling-albattani-ze3yta/OpenGarage/opengarage-mqtt.groovy
   and click **Save**.
4. **Devices → Add Device → Virtual**, one per door, with type **OpenGarage MQTT**.
5. In each device's **Preferences**, enter the same broker details and topic, plus
   the OpenGarage IP address and device key. Reserve that IP in your router.

`mqttStatus` should become `connected`, and `healthStatus` `online`.

Leave the broker blank to use HTTP polling only.

## What it reports

| Attribute | Notes |
| --- | --- |
| `door`, `contact` | Standard garage door and contact sensor, for dashboards, rules and HSM |
| `doorState` | What OpenGarage reports, including `stopped`. `door` shows `stopped` as `open` |
| `commandStatus` | `pending`, `confirmed`, `failed`, or `ignored` (without Security+, OpenGarage skips a command if it already reports the door in that position). Trigger a rule on `failed` to hear about a door that didn't close |
| `light`, `remoteLock`, `obstruction` | Security+ 1.0/2.0 only |
| `protocolStatus`, `fault` | Security+ 2.0 only |
| `vehStatus`, `distance`, `rssi` | From the distance sensor and WiFi |
| `healthStatus`, `mqttStatus` | `healthStatus` goes `offline` when neither MQTT nor HTTP is working; `door` then keeps its last value |

Light, lock and obstruction changes can take up to 15 seconds to appear, because
the firmware pushes immediately only for door changes.

## Doors without native Security+ (including Security+ 3.0)

With **Security+ Version** set to `None`, OpenGarage only knows open or closed. The
driver shows `opening`/`closing` while a command it sent is in progress.

A ceiling-mounted distance sensor sees the door only when it is fully open, so it
reports **closed as soon as the door starts coming down**. To know the door really
closed, wire a magnetic switch to `G04` and `GND` so it detects the fully closed
position, and set **Sensor Logic** to *Switch Sensor Only*. Otherwise, keep a
separate contact or tilt sensor on the door.

## Troubleshooting

- **Security+ 2.0 won't respond.** Check, in order:
  1. The hardware is v2.3 or later (`has_swrx` is `1` at `http://<ip>/jc`).
  2. The *bottom* two OpenGarage terminals go to the opener's *wall button* terminals, red to red and white to white.
  3. **Security+ Version** is `2.0` (yellow Learn button).
  4. Firmware is 1.2.7, which fixes openers that stop responding after OpenGarage restarts.
  5. If status works but commands don't, use **Options → Basic → Regenerate Sec+ 2 Client ID**.

  `door_valid: 0` in `/jc` means no status is coming from the opener, which points to wiring or the Security+ version.
- **Security+ 2.0 only updates when someone uses the wall button.** If `recovery_status`
  says `No query response` while `door_valid` is `1`, OpenGarage is only overhearing
  the opener, and it drops door commands. Test with the wall panel disconnected. An
  880LMW on a LiftMaster 98022 has been seen to cause this.
- **The door moves but `commandStatus` is `failed`, or a command is `ignored` when it shouldn't be** (Security+ set to `None`).
  OpenGarage isn't detecting the door. Compare `dist` in `/jc` with the door open and
  closed, then set **Door Threshold** between the two. If `dist` barely changes, the
  sensor can't see the open door: move it, or use a magnetic switch. **Fix this before
  using `open` or `close` again.** In this mode both just press the button, so `open`
  on a door wrongly shown as closed will close it.
- **MQTT "Unable to connect to server".** Nothing answered at that broker address and
  port. Check that the broker is running and that both match.
- **MQTT is slow to return after a hub or broker restart.** OpenGarage waits 1 to 10
  minutes between failed reconnects. Meanwhile the driver polls over HTTP every
  minute and sends commands over HTTP, if the IP address and device key are set.
- **`mqttStatus` is `connected` but nothing arrives.** The topics don't match. They are
  case-sensitive, and OpenGarage uses its device name when its topic is blank.
- **"refused the command: unauthorized".** The device key in Preferences is wrong.

## Security

OpenGarage does not check its device key on MQTT commands, so **anyone who can
publish to your broker can open the door**. Use a broker password and keep the
broker off the internet. MQTT and the local HTTP API are not encrypted.

## Credits

[thebearmay](https://github.com/thebearmay/hubitat), ucdscott and jakubsuchy for the
original driver, and the [OpenGarage](https://github.com/OpenGarage/OpenGarage-Firmware) project.
