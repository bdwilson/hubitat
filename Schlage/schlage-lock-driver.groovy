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
 *  1.0.0 - Initial version: Lock, Lock Codes, Battery, Refresh, Health Check.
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
}

def installed() {
    sendEvent(name: "checkInterval", value: 0, descriptionText: "health is tracked by the Schlage WiFi Locks app")
}

def updated() { }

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
