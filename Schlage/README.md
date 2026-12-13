# Schlage WiFi Locks

Hubitat app for Schlage WiFi locks (Encode, Encode Plus, Encode Lever, Arrive,
Sense Pro, Selene), using the same Schlage cloud API as the Schlage Home app.
It creates a lock device for each lock on your Schlage account.

This is a fork of [schwark/hubitat-schlage](https://github.com/schwark/hubitat-schlage)
(MIT License, see [LICENSE](LICENSE)). Lock-type detection and lock-state handling
were ported from [pyschlage](https://github.com/dknowles2/pyschlage), the library
behind Home Assistant's Schlage integration.

## Install

1. In Hubitat, go to **Apps Code → New App**, paste in
   https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/claude/bold-ride-xl6e1k/Schlage/schlage.groovy
   and click **Save**.
   - **Already using schwark's version?** Open the existing **Schlage WiFi Locks**
     app code, replace it with the file above and click **Save**. The app name and
     namespace haven't changed, so your app instance and lock devices stay the same.
2. Go to **Apps → Add User App → Schlage WiFi Locks**.
3. Enter the username and password you use for the Schlage Home app, then click **Done**.

A **Generic Component Lock** device is created for each lock, named after the
lock in the Schlage app.

## Polling

The Schlage cloud doesn't push changes, so the app polls it. Lock state and
access codes are checked on separate schedules, both set in the app:

| Setting | Default | Options | What it fetches |
| --- | --- | --- | --- |
| Check lock state and activity every | 1 minute | 1, 5, 10, 15, 30 min, 1 hour | lock state + new activity log entries (2 calls per lock, plus 1 for the account) |
| Check access codes every | 1 hour | 15, 30 min, 1, 3, 6, 12 hours, daily, never | access codes (1 call per lock) |

Clicking **Done** in the app, or **Refresh** on a lock device, refreshes everything at
once. **Get Codes** on a lock device reads its codes straight away. The app logs in only
when its login token is close to expiring, not on every poll.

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
- No battery level, auto-lock or beeper settings yet.

## Credits

- Original app: [Schwark Satyavolu](https://github.com/schwark/hubitat-schlage)
- Device-type and lock-state handling: [pyschlage](https://github.com/dknowles2/pyschlage) by David Knowles
