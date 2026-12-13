/**
 *  Schlage WiFi Lock (child driver for the Schlage WiFi Locks app)
 *
 *  https://github.com/bdwilson/hubitat/tree/master/Schlage
 *
 *  All cloud work is done by the parent app; this driver forwards commands to
 *  it and declares the attributes the app reports.
 *
 *  healthStatus follows the convention used across this repo (and most
 *  community drivers): "online"/"offline", changed only on a transition, so it
 *  creates an event only when health actually changes. The time of the last
 *  successful update is kept in the device's Data section (lastUpdate), not as
 *  an attribute, so it doesn't create an event on every poll.
 *
 *  Each lock polls on its own schedule, set in this device's Preferences
 *  (lock state/activity and access codes separately). The schedules run here
 *  and ask the parent app to do the cloud calls for this lock only.
 *
 *  1.0.0 - Initial version: Lock, Lock Codes, Battery, Refresh, Health Check,
 *          per-lock polling intervals.
 */

metadata {
    definition(
        name: "Schlage WiFi Lock",
        namespace: "bdwilson",
        author: "bdwilson",
        importUrl: "https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/claude/bold-ride-xl6e1k/Schlage/schlage-lock-driver.groovy"
    ) {
        capability "Actuator"
        capability "Lock"
        capability "LockCodes"
        capability "Battery"
        capability "Refresh"
        capability "HealthCheck"

        attribute "healthStatus", "enum", ["online", "offline"]
        // Why the lock is offline (or "" when online), e.g. "not connected to WiFi"
        attribute "healthReason", "string"
    }

    preferences {
        input name: "stateInterval", type: "enum", title: "Check lock state and activity every", defaultValue: "1",
            options: ["1": "1 minute", "5": "5 minutes", "10": "10 minutes", "15": "15 minutes", "30": "30 minutes", "60": "1 hour"]
        input name: "codesInterval", type: "enum", title: "Check access codes every", defaultValue: "60",
            options: ["15": "15 minutes", "30": "30 minutes", "60": "1 hour", "180": "3 hours", "360": "6 hours",
                      "720": "12 hours", "1440": "Daily", "0": "Never (only on Get Codes / Refresh)"]
    }
}

def installed() {
    sendEvent(name: "checkInterval", value: 0, descriptionText: "health is tracked by the Schlage WiFi Locks app")
    syncSchedules(true)
}

def updated() {
    def iv = syncSchedules(true)
    parent?.componentSetIntervals(device, iv.state, iv.codes)
}

// Called from installed()/updated() and by the parent app on every account sync,
// so a lock switched to this driver from Generic Component Lock starts polling
// without anyone having to save its preferences. Reschedules only when the
// settings changed (or force), so the random start offset stays put. Returns the
// intervals instead of calling back into the app, which may be mid-execution.
def syncSchedules(force = false) {
    def stateMin = (stateInterval ?: "1") as String
    def codesMin = (codesInterval ?: "60") as String
    def key = "${stateMin}/${codesMin}"
    if(force || state.schedKey != key) {
        unschedule("pollState")
        unschedule("pollCodes")
        scheduleEvery(stateMin, "pollState")
        scheduleEvery(codesMin, "pollCodes")
        state.schedKey = key
    }
    return [state: stateMin as int, codes: codesMin as int]
}

// Every <minutes> ('0' = never), starting at a random second/minute so locks
// don't all poll the cloud at the same moment.
private void scheduleEvery(String minutes, String handler) {
    int m = minutes as int
    if(m <= 0) return
    def rnd = new Random()
    String cron
    if(m < 60) cron = "${rnd.nextInt(60)} */${m} * ? * *"
    else if(m < 1440) cron = "${rnd.nextInt(60)} ${rnd.nextInt(60)} */${m.intdiv(60)} ? * *"
    else cron = "${rnd.nextInt(60)} ${rnd.nextInt(60)} 3 ? * *"
    schedule(cron, handler)
}

def pollState() { parent?.componentPollState(device) }

def pollCodes() { parent?.componentPollCodes(device) }

def lock() { parent?.componentLock(device) }

def unlock() { parent?.componentUnlock(device) }

def refresh() { parent?.componentRefresh(device) }

// HealthCheck: ask the app to poll the Schlage cloud now and update healthStatus.
def ping() { parent?.componentPing(device) }

def getCodes() { parent?.componentGetCodes(device) }

def deleteCode(codePosition) { parent?.componentDeleteCode(device, codePosition) }

def setCode(codePosition, pinCode, name = null) {
    log.warn "${device.displayName}: adding or changing access codes from Hubitat isn't supported yet - use the Schlage Home app"
}

def setCodeLength(pinCodeLength) {
    log.warn "${device.displayName}: the code length is set by the lock and can't be changed from Hubitat"
}
