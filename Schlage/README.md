# Schlage WiFi Locks

Hubitat app for Schlage WiFi locks (Encode, Encode Plus, Encode Lever, Arrive,
Sense Pro, Selene), using the same Schlage cloud API as the Schlage Home app.
It creates a lock device for each lock on your Schlage account.

This is a fork of [schwark/hubitat-schlage](https://github.com/schwark/hubitat-schlage)
(MIT License, see [LICENSE](LICENSE)). Lock-type detection and lock-state handling
were ported from [pyschlage](https://github.com/dknowles2/pyschlage), the library
behind Home Assistant's Schlage integration.

## Install

The easiest way is [Hubitat Package Manager](https://hubitatpackagemanager.hubitatcommunity.com/):
**Install → Search by Keywords → Schlage**, which installs the app and the driver
and keeps them updated. If you're switching from schwark's version, you may need to
remove its HPM package (choose to keep the app and devices) or install by hand.
Otherwise, install manually:

1. **Drivers Code → New Driver**: paste
   https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/master/Schlage/schlage-lock-driver.groovy
   and click **Save**. This is the **Schlage WiFi Lock** device driver. It adds
   health, battery and ping. Without it the app falls back to Hubitat's built-in
   Generic Component Lock.
2. **Apps Code → New App**: paste
   https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/master/Schlage/schlage.groovy
   and click **Save**.
   - **Already using schwark's version?** Open the existing **Schlage WiFi Locks**
     app code, replace it with the file above and click **Save**. The app name and
     namespace haven't changed, so your app instance and lock devices stay the same.
     To get health and battery on an existing lock, open its device page, change
     **Type** to **Schlage WiFi Lock** and click **Save Device**. The device keeps
     its ID, so your automations keep working.
3. **Apps → Add User App → Schlage WiFi Locks**, enter the username and password you
   use for the Schlage Home app, and click **Done**.

A lock device is created for each lock, named after the lock in the Schlage app.

## Polling

The Schlage cloud doesn't push changes, so the locks are polled. **Each lock sets
its own schedule** on its device page under **Preferences** (Schlage WiFi Lock
driver), with separate intervals for lock state and access codes:

| Device preference | Default | Options | What it fetches |
| --- | --- | --- | --- |
| Check lock state and activity every | 1 minute | 1, 5, 10, 15, 30 min, 1 hour | that lock's state + new activity log entries (2 calls) |
| Check access codes every | 1 hour | 15, 30 min, 1, 3, 6, 12 hours, daily, never | that lock's access codes (1 call) |

So a busy front door can be checked every minute while a rarely used side door
is checked every 30 minutes. The schedules run on the device and only fetch that
lock.

The app also:

- re-reads the whole account **hourly** (and when you click **Done**) to pick up
  locks you added, removed or renamed in the Schlage app.
- re-checks health every 5 minutes without calling the cloud, so a lock whose
  polling stopped is still marked offline.
- polls any lock still on **Generic Component Lock**, which has no preferences, on
  its own schedule. Those two intervals appear on the app page only while such a
  lock exists.

**Refresh** on a lock device or **Done** in the app refreshes everything at once,
**Ping** checks that one lock now, and **Get Codes** reads its codes now. The app
logs in only when its login token is close to expiring, not on every poll.

## Features

- Lock / unlock (you can turn off **Allow Unlocking** to block unlocks).
- Lock state for every value the cloud reports:

  | Schlage state | Hubitat `lock` |
  | --- | --- |
  | locked, deadlocked | `locked` |
  | unlocked, passage mode | `unlocked` |
  | jammed, motor jammed | `unknown` (a warning is logged) |
  | unknown / invalid | `unknown` |

- Logs each lock's new activity (who locked or unlocked it and how) at info level, oldest first, using Schlage's full list of event codes.
- Access codes: **Get Codes** (and every refresh) fills the lock device's
  `lockCodes` attribute (`{"<position>": {"name": ..., "code": ...}}`), plus
  `codeLength` and `maxCodes`, and logs the code names. **Delete Code**
  removes a code by position. Adding codes from Hubitat isn't supported yet:
  add them in the Schlage Home app.
- Optional names for Apple Home Key users, so log entries show who used them.
- Health: `healthStatus` (online/offline) with a reason, last successful update,
  battery and **Ping** on each lock, plus login and polling status on the app page.
  See [Health](#health).

## Health

Use these to check the integration is working:

| Where | What it shows |
| --- | --- |
| Lock device `healthStatus` | `online` / `offline`. Changes only when health changes, so a healthy lock creates no health events. Use it in Rule Machine, Device Watchdog, etc. |
| Lock device `healthReason` | Why it's offline, e.g. `Schlage login failing: … Incorrect username or password.`, `no update from the Schlage cloud since …`, `lock is not connected to the Schlage cloud (check its WiFi)`, `lock is in Bluetooth mode`. Empty when online. |
| Lock device **Data** → `lastUpdate` | Time of the last successful update from the Schlage cloud. It's a data value rather than an attribute, so it doesn't add an event on every poll. |
| Lock device `battery` | Battery % reported by the lock. |
| Lock device **Ping** | Polls the Schlage cloud now and logs the lock's health and last update time. |
| App page → **Status** | Last successful login, lock-state check and access-code check, with the current error and when it started failing, plus each lock's health, battery and last update. |
| App name in the Apps list | `(online)`, `(n of m offline)` or `(offline)`. |

A lock goes `offline` when it has had no successful update for longer than
**Mark a lock offline after no successful update for** (app setting). The default,
**Auto**, is 3 of *that lock's* missed checks and at least 5 minutes. A lock
checked every 1 minute goes offline after 5 minutes, one checked every 30 minutes
after 90. A lock also goes offline straight away if
Schlage reports it isn't connected to WiFi or is in Bluetooth mode. The app's own
status turns `offline` as soon as a Schlage login or lock-state check fails, so you
can see a problem before the locks time out.

The `healthStatus`/`healthReason` attributes, `battery`, **Ping** and per-lock
polling need the **Schlage WiFi Lock** driver. With Generic Component Lock, use the
app page status.

## Lock / Unlock Method

| Setting | Behaviour |
| --- | --- |
| `auto` (default) | WiFi locks get `PUT devices/{id}` with a new `lockState`. Bridge-connected locks (Sense through the Wi-Fi Adapter) get a `changelockstate` command. If the first request is rejected, the other one is tried. |
| `put` | Always use the WiFi `PUT` request. |
| `post` | Always use the `changelockstate` command. |

WiFi locks are detected by the `devicetypeId` prefix the Schlage cloud reports:
`be489` (Encode), `be499` (Encode Plus), `fe789` (Encode Lever), `be459`
(Arrive), `be889` (Sense Pro), `gselent`/`gselsec`/`sselent`/`sselsec`
(Selene). The rest of the ID is the connection type and, on newer models, a
generation number, e.g. `be489wifi`, `be489wb2`, `be489wifi2`, `be489wb3`.

## Troubleshooting

- **2nd-gen Encode (BE489WB2) or another newer lock won't lock/unlock.** Fixed
  in 1.1.0. Older versions checked `modelName` in lowercase, so a model name
  like `BE489WB…` (or a missing model name) was never treated as WiFi. The lock
  command went down the bridge-only path and failed. 1.1.0 uses `devicetypeId`.
  If a lock still fails, turn on **Enable debugging** and send a lock command.
  The debug log shows the lock's type, model and which request was used, and
  any error includes the HTTP status and response body.
- **Only some of your locks show up, with `No such property: name for class:
  java.util.LinkedHashMap$Entry` in the logs.** Fixed in 1.1.0. When a lock's
  activity log named a known user (e.g. "Locked by mobile device") or access
  code, the user/code lookup crashed and the refresh stopped, so locks later
  on the account were never created. Each lock now refreshes on its own, so one
  lock's error can't hide the others.
- **The same activity log lines repeat every minute.** Fixed in 1.1.0. With more
  than one lock, older versions tracked the last log entry for only one lock.
  Logs are now tracked per lock and printed oldest first with the lock's name.
- **Login fails with "Incorrect username or password" in late December, even
  though the password is right.** Fixed in 1.1.0. The login signs a timestamp,
  and older versions wrote its year as the week-based year. From the last Sunday
  of December until Jan 1 that's next year, so Schlage rejected the signature.
  Failed logins now also wait before retrying (1, 2, 4 … up to 30 minutes)
  instead of retrying on every check. Clicking **Done** in the app retries at once.
- **Locks never went offline when the Schlage login stopped working.** Fixed
  in 1.1.0. Older versions only wrote login errors to the debug log and then kept
  using a missing or expired token. Login failures now show on the app page,
  set the locks' `healthReason`, and mark them offline after the threshold. A token
  the Schlage cloud rejects (HTTP 401) is dropped and the next check logs in again.
- **Get Codes seems to do nothing.** Fixed in 1.1.0. Older versions read the
  codes into app state but never put them on the lock device or logged them.
- **Debug logs showed your password or tokens.** Older versions logged the
  Schlage password, login tokens and lock tokens with debugging on. 1.1.0
  removes those lines and redacts tokens, emails and codes from debug output.
  If you ever shared logs from an older version, change your Schlage password.
- **Warning that a lock is "in Bluetooth mode".** Its `devicetypeId` ends in
  `ble`, which means it isn't connected to the Schlage cloud. Its state may be
  out of date and commands won't reach it. Reconnect it to WiFi in the Schlage
  Home app.
- **Lock shows `unknown`.** The lock reported jammed or an unknown state. Check
  the lock and the logs.

## Limitations

- Cloud only: it needs internet access and the Schlage cloud service.
- Polls (every minute by default), so changes made at the lock can take up to one polling interval to show.
- No auto-lock or beeper settings yet.

## Credits

- Original app: [Schwark Satyavolu](https://github.com/schwark/hubitat-schlage)
- Device-type and lock-state handling: [pyschlage](https://github.com/dknowles2/pyschlage) by David Knowles
