# Scrypted Connect for Hubitat

Support / discussion: [Hubitat Community release thread](https://community.hubitat.com/t/release-scrypted-connect-scrypted-nvr-detections-and-notification-muting/167560)

Connects [Scrypted NVR](https://scrypted.app) to Hubitat:

1. **Virtual motion sensors for verified detections.** Each selected camera gets a Hubitat
   device whose `motion` goes **active** when Scrypted NVR verifies a person, vehicle, animal
   or package (you choose which), and **inactive** once nothing has been detected for a
   configurable number of seconds. Raw pixel motion is ignored.
2. **Mute Scrypted's own notifications** for one camera or all cameras, either for a set
   time or until turned back on, while **Scrypted keeps recording**. Hubitat never sends
   alerts itself; Scrypted's native app notifications stay in charge.
3. **Home / Away.** Mute chosen cameras automatically while Hubitat is in a Home mode, but
   turn them back on during sleep schedules (e.g. 11pm–6am daily).
4. **Camera snapshots for dashboards.** Each camera device has a link to a current picture,
   for use in an Image tile, with an optional second link that works away from home. An
   optional second device per camera shows the last thing it detected.

Works with Scrypted on any platform (Docker, macOS, the Home Assistant add-on, ...), as long
as Hubitat can reach Scrypted's HTTP port (11080 by default) on your LAN.

## How it works

```
Scrypted                                         Hubitat
┌───────────────────────────────┐  detection     ┌────────────────────────────────┐
│ Scrypted Connect bridge       │ ─────────────▶ │ Scrypted Connect app           │
│ (a Scrypted Script)           │  POST /event   │  ├─ Scrypted Connect Hub       │
│  - watches camera detections  │                │  │   (mute/unmute all)          │
│  - mutes/unmutes notifications│ ◀───────────── │  ├─ one Camera device each      │
│    via NVR notifier settings  │  mute/unmute   │  └─ Motion Disabler child apps  │
└───────────────────────────────┘  (bearer token)└────────────────────────────────┘
```

* **Detections:** the bridge listens to each camera's Scrypted NVR object detections. Frames
  labelled `motion` (raw motion) or `clip` (internal) are ignored, as are types you didn't
  select and detections below the confidence threshold. Camera-native names are folded in
  (`people` → person, `dog_cat` → animal).
* **Muting:** Scrypted NVR has no per-camera on/off for notifications; instead each
  notifier (each phone/Mac/browser running the Scrypted app) has a **Custom Notifications**
  list. To mute a camera the bridge adds it to that list on **every** notifier with no
  notification types selected. Unmuting puts back exactly what was there before. Timed mutes
  are tracked inside Scrypted, so they end on time even if Hubitat is offline, and they
  survive a Scrypted restart.
* **Advanced Notifier:** the [Advanced Notifier](https://github.com/apocaliss92/scrypted-advanced-notifier)
  plugin ignores NVR Custom Notifications and checks its own per-camera **Notifications
  enabled** switch instead. The app's **When a camera is muted, silence** setting picks what
  a mute touches: **Auto** (default — NVR notifiers, plus Advanced Notifier's switch on any
  camera extended with it), **NVR only**, **Advanced Notifier only**, or **Both**. The
  switch's previous value is restored on unmute.

## Installation

### 1. Scrypted: install the bridge script

1. In Scrypted, open **Scripts** and click **+** to create a new script. Name it *Scrypted
   Connect*. Depending on your Scrypted install, **Scripts** is either its own entry in the
   side menu or under **Plugins**.
2. Replace its contents with
   [scrypted_connect-bridge.ts](https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/master/Scrypted/scrypted_connect-bridge.ts)
   and click **Save**. Use **Save**, not **Run**: Scrypted only stores a script on Save,
   and Run on an unsaved script fails with `"undefined" is not valid JSON`.
3. The script's console prints two lines you need for Hubitat:
   ```
   Bridge URL:   http://192.168.1.68:11080/endpoint/82/public/
   Bridge Token: 0123456789abcdef0123456789abcdef
   ```
   The token is generated once and kept across restarts.
4. Check the address in the Bridge URL. It's the one Scrypted sees for itself, which isn't
   always one Hubitat can reach. **If Scrypted runs in Docker** without host networking, it's
   the container's internal address, such as `172.17.0.2`. Replace it with the LAN address of
   the computer running Docker and keep the rest of the URL:
   ```
   Printed:  http://172.17.0.2:11080/endpoint/82/public/
   Use:      http://192.168.1.68:11080/endpoint/82/public/
   ```
   The container's port 11080 also has to be published (e.g. `-p 11080:11080`). If you publish
   it on a different port, use that port in the URL.
5. Open the Bridge URL in a browser on another device on your network. It should show
   `{"scryptedConnect":"0.4.0"}`; if it doesn't load there, Hubitat can't reach it either.

### 2. Hubitat: install the code

**Option A: Hubitat Package Manager (recommended).** In HPM choose **Install → Search by
Keywords**, search for *Scrypted Connect* and install it. HPM installs the app and its
drivers and enables OAuth for the app. Tick *Scrypted Connect Child - Motion Disabler*
too if you want Motion Disablers.

**Option B: manual install.**

* **Drivers Code → New Driver**, paste and save each of:
  * [Scrypted Connect Hub](https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/master/Scrypted/scrypted_connect-hub-driver.groovy)
  * [Scrypted Connect Camera](https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/master/Scrypted/scrypted_connect-camera-driver.groovy)
  * [Scrypted Connect Last Detection](https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/master/Scrypted/scrypted_connect-last-detection-driver.groovy)
* **Apps Code → New App**, paste and save each of:
  * [Scrypted Connect](https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/master/Scrypted/scrypted_connect-app.groovy)
    — then click **OAuth → Enable OAuth in App → Update**. This is required: Scrypted
    delivers detections to the app's OAuth endpoint.
  * [Scrypted Connect Child - Motion Disabler](https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/master/Scrypted/scrypted_connect-motion-disabler-child-app.groovy) (optional)

### 3. Hubitat: configure the app

1. **Apps → Add User App → Scrypted Connect.**
2. Paste the **Bridge URL** (with the address corrected if you run Docker) and **Bridge
   Token** from step 1.
3. Pick the detection types that should make a camera's motion sensor active (default:
   person, vehicle, animal, package), the minimum confidence (default 0.6) and how many
   seconds without a detection before it goes inactive (default 30).
4. Click **Next**, select the cameras to create Hubitat devices for and, if you like, the
   cameras that should get a **Last Detection** image device, then click **Done**.
5. Optionally open the app again and add **Motion Disablers** or set up **Home / Away**.

The app re-sends its settings (including its callback URL) to the bridge every 5 minutes,
which also serves as the health check.

## Upgrading

**Coming from 0.3.0 or earlier, you need a new bridge script.** HPM updates the Hubitat app and drivers but can't
update Scrypted. In Scrypted, open your *Scrypted Connect* script under **Scripts** (in the side
menu, or under **Plugins**), replace its contents with the current
[scrypted_connect-bridge.ts](https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/master/Scrypted/scrypted_connect-bridge.ts)
(0.4.0) and click **Save**. Edit the existing script rather than adding a new one, so the
Bridge URL and Token stay the same. Then open the Hubitat app and click through to **Done**.

Until the script is updated, detections and muting keep working but none of the picture
features do. To check which version is running, open the Bridge URL in a browser.

## Devices

### Scrypted Connect Camera (one per selected camera)

| | |
|---|---|
| `motion` | `active` while a selected detection type is being seen; `inactive` after the quiet period |
| `objects` | detected types, e.g. `person, vehicle`; `none` when inactive |
| `score`, `labels`, `lastDetection`, `lastActive`, `lastInactive`, `duration` | details of the current/last detection (`labels` = recognized faces/plates, if any) |
| `switch` | `on` = Scrypted notifications enabled for this camera, `off` = muted |
| `notifications`, `mutedUntil` | mute status and when it ends (`until unmuted` for indefinite mutes) |
| `mute(seconds)` | mute for a period (blank = until `unmute`/`on`) |
| `unmute()` | restore notifications now |
| `imageUrl`, `refreshRate` | same attributes as Hubitat's Virtual Image device: the cloud link if there is one, otherwise the local one, and the seconds between refreshes |
| `snapshotUrl` | link to a current picture, on your own network |
| `snapshotUrlCloud` | the same from anywhere; `none` unless turned on in the app |

Preference **Safety timeout** (default 900 s) forces `motion` inactive if Scrypted never
reports the end of a detection (for example if Scrypted restarts mid-detection).
Preference **Picture refresh rate** (default 60 s) sets `refreshRate`.

**Why was it muted?** Each mute / unmute event's **Description Text** (in the device's
**Events** tab, and in the log while *Log mute / unmute descriptions* is on) names what
caused it, for example:

| Name | Value | Description Text |
|---|---|---|
| switch | off | Doorbell notifications muted until 2026-11-09 18:42:10 (Motion Disabler 'Front Door': Front Door Lock unlocked) |
| mutedUntil | 2026-11-09 18:44:30 | Doorbell notifications mute now ends 2026-11-09 18:44:30 (Motion Disabler 'Garage': Garage Door open) |
| switch | on | Doorbell notifications restored (timed mute ended) |
| switch | off | Doorbell notifications muted until unmuted (Home / Away: Home mode Day) |
| switch | on | Doorbell notifications restored (Home / Away: sleep time started) |

The cause shows as the Motion Disabler and its triggering device, Home / Away and the mode
or sleep time, or the camera / hub device's own switch or command (a Rule Machine rule
turning the device off shows up as *switch off*). *Timed mute ended* and *unmuted in
Scrypted* mean Scrypted restored it on its own.

### Scrypted Connect Last Detection (optional)

A picture of the last thing a camera detected. Pick the cameras under **Last Detection
pictures** on the app's camera page; each gets its own device, such as *Doorbell Last
Detection*, so a dashboard can show it, the live picture on the camera device, or both.

| | |
|---|---|
| `imageUrl`, `refreshRate` | as on the camera device; blank until something is detected, and refreshed every 10 s by default |
| `snapshotUrl`, `snapshotUrlCloud` | the local and cloud links to this picture |
| `objects`, `labels`, `score`, `detectedAt` | what is in the picture and when |
| `pictureSource` | `detection` = the frame Scrypted detected it in; `snapshot` = a snapshot taken at that moment, because Scrypted didn't offer the frame |

It uses the detection types and confidence chosen in the app. During one detection the picture
is replaced if a clearly more confident frame comes along. Scrypted keeps one picture per
camera, and deletes it when you unselect the camera.

### Scrypted Connect Hub

| | |
|---|---|
| `switch` | `off` = every Scrypted camera muted; `on` otherwise. Turning it off/on mutes/unmutes all cameras |
| `muteAll(seconds)`, `unmuteAll()` | mute every Scrypted camera for a period / restore all |
| `notifications` | `enabled`, `partially muted` or `muted` |
| `mutedCameras`, `totalCameras` | counts across all Scrypted cameras |
| `healthStatus` | `online` / `offline` — whether the bridge answered the last request |
| `homeMode` | `away`, `home` (muting the Home cameras), `sleeping` (home, inside a sleep window) or `off` (not set up) |

### Motion Disabler (child app)

Mutes the selected cameras for N seconds whenever a chosen contact, lock, motion, presence or
switch event happens, e.g. unlocking the front door mutes the Doorbell for 2 minutes. Repeated
triggers extend the mute. Turning a switch off is a trigger only if you select **On turned
off**. Don't use a camera's own Scrypted Connect device, as a motion sensor or a switch, as a
trigger for that same camera.

### Home / Away

Open the app and choose **Home / Away**:

* **Modes that count as Home:** e.g. *Day*, *Evening*. Every other mode is Away.
* **When home, mute Scrypted notifications from:** any Scrypted camera, with or without a
  Hubitat device (e.g. the back yard cameras while you're out there anyway).
* **But re-enable them while I sleep:** add as many sleep times as you like, each with a
  start, an end and *Every day*, *Weekdays*, *Weekends* or specific days. A time that runs past
  midnight belongs to the day it starts: *Weekdays 11pm–6am* covers Monday night through
  Friday night, ending Saturday 6am.

In a Home mode outside sleep time the chosen cameras are muted until unmuted; switching to
an Away mode or reaching a sleep time restores them. The app re-checks every 5 minutes, so it
catches up after a hub reboot.

How it interacts with other muting:

* If you unmute a camera by hand while home, it stays unmuted until the next Home / Away /
  sleep change.
* A camera that was already muted until unmuted (by you or the Hub switch) when Home starts is
  left alone, and Home / Away won't unmute it later.
* A Motion Disabler on a camera Home / Away has muted can't shorten the mute. When Home ends,
  the camera is restored even if a Motion Disabler's time hadn't run out yet.

### Snapshots

To show a camera on a Hubitat dashboard, add a tile with the **Image** template, paste the
camera device's `snapshotUrl` as the image URL and set how often it refreshes.

Dashboards that show **Virtual Image devices**, such as
[cf-hubitat-dashboard](https://github.com/bdwilson/cf-hubitat-dashboard) and
[hubitat-native-dashboard](https://github.com/bdwilson/hubitat-native-dashboard), can use the
camera device directly: make sure Maker API includes it, then pick it for an image tile. They
read its `imageUrl` and `refreshRate`. A dashboard served over `https` needs the cloud link
turned on, because browsers block `http` pictures there.

* **`snapshotUrl`** is plain `http` on your own network. Browsers may block it on a dashboard
  opened through Hubitat's `https` cloud link, even at home; use the cloud link there.
* **`snapshotUrlCloud`** goes through the
  [Scrypted Cloud plugin](https://github.com/koush/scrypted/tree/main/plugins/cloud). Install it in
  Scrypted and log in, then turn on **Also create snapshotUrlCloud links** in the app and click
  through to **Done**. The links appear on the camera devices shortly afterwards.

**Anyone who has a link can see that camera's picture**, because Image tiles can't log in. Each
link works for one camera and can't mute or change anything. Turning the cloud setting off
stops the cloud links; turning it on again brings the same ones back. **Reset all snapshot
links** in the app permanently stops every old link, local and cloud, and makes new ones to
paste into your tiles.

Requests within 3 seconds of each other share one picture. Scrypted may answer with a slightly
older cached picture, and sleeping battery cameras aren't woken, so theirs can be much older.

### Rule Machine examples

* *Turn notifications off while we're in the backyard, back on later:* turn the camera
  device **off**, wait, turn it **on** — or call `mute` with a number of seconds and let
  Scrypted restore it.
* *Lights on when a person is at the front door:* trigger on the Doorbell device's
  `motion` becoming active, optionally conditioned on `objects` containing `person`.

## Known limitations

* Home / Away runs in Hubitat. Its mutes and restores happen when Hubitat is up; a timed
  `mute(seconds)` is tracked by Scrypted instead.
* Muting covers the **Scrypted NVR app notifiers** (the phones/Macs/browsers listed in
  Scrypted's notifier devices). Other notification paths you've built yourself (e.g. Home
  Assistant automations) aren't touched.
* A camera that already has your own **Custom Notifications** on a notifier is handled:
  muting saves those settings and unmuting restores them. Don't edit a camera's Custom
  Notifications in the Scrypted UI while it's muted; unmuting will put back the values from
  before the mute.
* While a camera is muted, a phone that is newly registered with Scrypted only gets the
  mute applied the next time the camera is muted.
* If a camera is deleted and re-added in Scrypted it may get a new identity; select it
  again in the app (the old Hubitat device is removed when you unselect it).
* The bridge's HTTP endpoint is reachable by anything on your LAN that can reach Scrypted;
  every request except a bare version check and snapshot links (which contain their own
  secret) requires the bridge token.

## Troubleshooting

* **App says it can't reach the bridge:** open the Bridge URL in a browser from the same
  network — it should return `{"scryptedConnect":"0.4.0"}`. If Scrypted runs in Docker, the
  address the console printed may be the container's internal one; use the Docker computer's
  LAN address instead (see step 1 of the installation). If the script was re-created,
  its URL (the number after `/endpoint/`) changes; copy the new one from the console.
* **`snapshotUrl` is `none`:** the bridge script is older than 0.4.0 (HPM doesn't update it:
  paste the current one into Scrypted and **Save**), or the camera can't take pictures in
  Scrypted; enabling Scrypted's Snapshot plugin on it adds that.
* **`snapshotUrlCloud` is `none`:** check that the Scrypted Cloud plugin is installed and logged
  in. The app's camera page shows the error Scrypted gave.
* **A Last Detection picture doesn't show the person or car:** if `pictureSource` is `snapshot`,
  the picture was taken just after the detection and the subject may have left. The bridge
  script's console in Scrypted says why the detection frame wasn't used.
* **`createAccessToken` / OAuth error in the Hubitat log:** enable OAuth for the
  Scrypted Connect app in **Apps Code**, then open the app and click **Done**.
* **Motion never goes active:** confirm Scrypted NVR object detection is enabled on the
  camera and that the selected types match what it detects (a camera's own AI may report
  `people`/`dog_cat`; those count as person/animal).

## Support

Questions, bug reports and feature requests: the
[Hubitat Community release thread](https://community.hubitat.com/t/release-scrypted-connect-scrypted-nvr-detections-and-notification-muting/167560).
Pull requests are welcome.
