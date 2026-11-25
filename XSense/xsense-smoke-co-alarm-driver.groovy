/**
 *  X-Sense Smoke and CO Alarm (child of X-Sense SBS50 Base Station)
 *  Version: 0.1.0
 *
 *  One device per detector paired to an SBS50 base station (e.g. XP0A-MR
 *  smoke + CO combo). Created and updated by the parent driver over local MQTT.
 *
 *  X-Sense reports battery only as Normal/Low, so the Battery capability is
 *  set to 100 (Normal) or 10 (Low); batteryStatus has the raw value.
 *
 *  Licensed under the Apache License, Version 2.0
 */
metadata {
    definition(
        name: "X-Sense Smoke and CO Alarm",
        namespace: "brianwilson-hubitat",
        author: "Brian Wilson",
        importUrl: "https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/home-page-updated-column-mskwi7/XSense/xsense-smoke-co-alarm-driver.groovy"
    ) {
        capability "SmokeDetector"
        capability "CarbonMonoxideDetector"
        capability "Battery"
        capability "Sensor"
        capability "Refresh"

        command "selfTest"
        command "mute"

        attribute "healthStatus", "enum", ["online", "offline"]
        attribute "carbonMonoxideLevel", "number"
        attribute "batteryStatus", "enum", ["normal", "low"]
        attribute "smokeFault", "enum", ["normal", "fault"]
        attribute "coFault", "enum", ["normal", "fault"]
        attribute "endOfLife", "enum", ["normal", "eol"]
        attribute "muted", "enum", ["normal", "muted"]
        attribute "selfTest", "enum", ["passed", "problem"]
        attribute "selfTestDetails", "string"
    }

    preferences {
        input "txtEnable", "bool", title: "Enable description text logging", defaultValue: true
    }
}

def installed() {
    sendEvent(name: "smoke", value: "clear")
    sendEvent(name: "carbonMonoxide", value: "clear")
}

def refresh() {
    parent?.refresh()
}

def selfTest() {
    logInfo "requesting self-test"
    parent?.childCommand(device.getDataValue("deviceId"), "self_test")
}

def mute() {
    logInfo "requesting mute"
    parent?.childCommand(device.getDataValue("deviceId"), "mute")
}

// Called by the parent with the entity key (smokealarm, coalarm, battery, ...)
// and the raw X-Sense status string (Detected/Cleared, Normal/Low, ...).
void parseState(String key, String raw) {
    String v = raw?.trim()
    switch (key) {
        case "online":
            emit("healthStatus", v.equalsIgnoreCase("Online") ? "online" : "offline")
            break
        case "smokealarm":
            emit("smoke", v.equalsIgnoreCase("Detected") ? "detected" : "clear", true)
            break
        case "coalarm":
            emit("carbonMonoxide", v.equalsIgnoreCase("Detected") ? "detected" : "clear", true)
            break
        case "co_ppm":
            if (v.isNumber()) sendEvent(name: "carbonMonoxideLevel", value: v as BigDecimal, unit: "ppm")
            break
        case "battery":
            boolean low = v.equalsIgnoreCase("Low")
            emit("batteryStatus", low ? "low" : "normal")
            sendEvent(name: "battery", value: low ? 10 : 100, unit: "%")
            break
        case "smokefault":
            emit("smokeFault", v.equalsIgnoreCase("Fault") ? "fault" : "normal")
            break
        case "cofault":
            emit("coFault", v.equalsIgnoreCase("Fault") ? "fault" : "normal")
            break
        case "lifeend":
            emit("endOfLife", v.equalsIgnoreCase("EOL") ? "eol" : "normal")
            break
        case "muted":
            emit("muted", v.equalsIgnoreCase("Muted") ? "muted" : "normal")
            break
        default:
            break   // unknown entity (newer firmware); ignore
    }
}

// Called by the parent with the parsed xsense/sbs50/<SN>_<id>/self_test/state JSON.
void parseSelfTest(Map result) {
    if (result == null) return
    boolean problem = result.problem as boolean
    emit("selfTest", problem ? "problem" : "passed")
    sendEvent(name: "selfTestDetails", value: groovy.json.JsonOutput.toJson(result))
}

private void emit(String name, String value, boolean alwaysLog = false) {
    String prev = device.currentValue(name)
    if (prev != value) {
        if (txtEnable != false || alwaysLog && value == "detected") {
            String msg = "${device.displayName} ${name} is ${value}"
            if (value == "detected") log.warn msg else log.info msg
        }
    }
    sendEvent(name: name, value: value, descriptionText: "${device.displayName} ${name} is ${value}")
}

private void logInfo(String msg) {
    if (txtEnable != false) log.info "${device.displayName}: ${msg}"
}
