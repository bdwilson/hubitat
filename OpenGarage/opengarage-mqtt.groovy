/**
 *  OpenGarage MQTT
 *
 *  https://github.com/bdwilson/hubitat/tree/master/OpenGarage
 *
 *  Near real-time driver for OpenGarage controllers running the stock firmware.
 *  Door changes are pushed over MQTT; the HTTP API is the fallback when the
 *  broker or the MQTT session is down. Create one device per door.
 *
 *  Based on the polling OpenGarage driver by Jean P. May, Jr. (thebearmay), with
 *  contributions by ucdscott and jakubsuchy:
 *  https://github.com/thebearmay/hubitat/blob/main/openGarage.groovy
 *
 *  Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 *  in compliance with the License. You may obtain a copy of the License at:
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software distributed under the License is distributed
 *  on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License
 *  for the specific language governing permissions and limitations under the License.
 *
 *  0.1.2 - commandStatus "ignored" (not "confirmed") when OpenGarage skipped a
 *          command because it already reports the door in that position.
 *  0.1.1 - Fix duplicate "door is ..." log lines; include the distance reading
 *          when a door never reports open or closed.
 *  0.1.0 - Initial version: MQTT push with HTTP fallback, command confirmation,
 *          contact sensor, Security+ light/lock/obstruction, health status.
 */

import groovy.json.JsonSlurper
import groovy.transform.Field

@Field static final Map DOOR_STATES = [0: "closed", 1: "open", 2: "stopped", 3: "closing", 4: "opening", 5: "unknown"]
@Field static final Map VEHICLE_STATES = [0: "not present", 1: "present", 2: "unknown", 3: "not available"]
@Field static final Map SECURITY_MODES = [0: "None", 1: "1.0", 2: "2.0"]
@Field static final Map API_RESULTS = [2: "unauthorized - check the device key", 16: "data missing", 17: "out of range",
                                       18: "bad format", 32: "not found", 48: "not permitted"]
// OpenGarage reports at least every 15 seconds over MQTT; three missed reports is stale.
@Field static final long STALE_MS = 45000L

metadata {
    definition(
        name: "OpenGarage MQTT",
        namespace: "bdwilson",
        author: "bdwilson",
        singleThreaded: true,
        importUrl: "https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/claude/dazzling-albattani-ze3yta/OpenGarage/opengarage-mqtt.groovy"
    ) {
        capability "Actuator"
        capability "Sensor"
        capability "GarageDoorControl"
        capability "DoorControl"
        capability "ContactSensor"
        capability "Initialize"
        capability "Refresh"
        capability "HealthCheck"

        // What OpenGarage reports. "door" shows "stopped" as "open", because
        // Hubitat's door attribute has no stopped value.
        attribute "doorState", "enum", ["closed", "open", "stopped", "closing", "opening", "unknown"]
        attribute "commandStatus", "enum", ["none", "pending", "confirmed", "ignored", "failed"]
        attribute "distance", "number"
        attribute "vehStatus", "string"
        attribute "rssi", "number"
        attribute "securityPlus", "string"
        // Security+ 1.0/2.0 only
        attribute "light", "enum", ["on", "off", "unknown"]
        attribute "remoteLock", "enum", ["locked", "unlocked", "unknown"]
        attribute "obstruction", "enum", ["clear", "detected", "unknown"]
        // Security+ 2.0 only
        attribute "protocolStatus", "string"
        attribute "fault", "string"

        attribute "healthStatus", "enum", ["online", "offline"]
        attribute "mqttStatus", "enum", ["connected", "disconnected", "disabled"]

        command "toggleDoor"
        command "lightOn"
        command "lightOff"
        command "toggleLight"
        command "toggleRemoteLock"
        command "rebootDevice"
    }
}

preferences {
    input name: "mqttBroker", type: "text", title: "MQTT broker IP address",
        description: "Your hub's own IP for the hub's built-in broker, or an external broker. Blank = HTTP polling only."
    input name: "mqttPort", type: "number", title: "MQTT broker port", defaultValue: 1883
    input name: "mqttUser", type: "text", title: "MQTT username"
    input name: "mqttPass", type: "password", title: "MQTT password"
    input name: "mqttTopic", type: "text", title: "MQTT topic",
        description: "Exactly as set in OpenGarage. Must be different for each door."
    input name: "devIP", type: "text", title: "OpenGarage IP address",
        description: "Recommended with MQTT too: used for refresh and as the fallback."
    input name: "devPort", type: "number", title: "OpenGarage HTTP port", defaultValue: 80
    input name: "devPwd", type: "password", title: "OpenGarage device key",
        description: "Needed for commands over HTTP and for reboot"
    input name: "pollRate", type: "number", title: "Polling interval in seconds, when no MQTT broker is set (0 = off)",
        defaultValue: 15
    input name: "travelTime", type: "number", title: "Seconds to wait for a command to finish",
        description: "Warning beeps plus door travel. After this the command is marked failed.", defaultValue: 45
    input name: "distanceDelta", type: "number", title: "Report distance only when it changes by this many cm", defaultValue: 5
    input name: "txtEnable", type: "bool", title: "Enable descriptionText logging", defaultValue: true
    input name: "logEnable", type: "bool", title: "Enable debug logging (30 minutes)", defaultValue: false
}

// ---------- Lifecycle ----------

void installed() {
    sendEvent(name: "door", value: "unknown")
    sendEvent(name: "commandStatus", value: "none")
}

void updated() {
    initialize()
    if (logEnable) runIn(1800, "logsOff")
}

// Runs on hub boot and after preferences are saved
void initialize() {
    unschedule()
    state.remove("pending")
    state.remove("alreadyThere")
    state.lastReport = state.lastReport ?: 0
    disconnectMqtt()
    if (mqttEnabled()) {
        if (topicValid()) connectMqtt()
    } else {
        setAttr("mqttStatus", "disabled")
        if (pollSeconds() > 0) runIn(1, "pollLoop")
    }
    runEvery1Minute("watchdog")
    if (devIP) httpPoll()
}

void uninstalled() {
    disconnectMqtt()
}

void logsOff() {
    device.updateSetting("logEnable", [value: "false", type: "bool"])
}

// ---------- Commands ----------

void open()  { doorCommand("open") }
void close() { doorCommand("close") }

void toggleDoor() {
    if (txtEnable) log.info "${device.displayName}: toggling door"
    send("click", [click: "1"])
}

private void doorCommand(String action) {
    if (txtEnable) log.info "${device.displayName}: ${action} requested"
    String target = (action == "open") ? "open" : "closed"
    state.pending = target
    // Without Security+, OpenGarage does nothing if it thinks the door is already there
    state.alreadyThere = toInt(state.secv, 0) == 0 && state.rawDoor == target
    setAttr("commandStatus", "pending")
    if (!send(action, [(action): "1"])) {
        finishCommand("failed")
        return
    }
    runIn(Math.max(5, toInt(travelTime, 45)), "commandTimeout")
    renderDoor()
}

void lightOn()  { setLight("on") }
void lightOff() { setLight("off") }

// OpenGarage can only toggle the light, so only toggle from a known state.
private void setLight(String wanted) {
    String current = device.currentValue("light")
    if (!(current in ["on", "off"])) {
        log.warn "${device.displayName}: light state is unknown, not toggling (the light needs Security+ 1.0 or 2.0)"
    } else if (current != wanted) {
        toggleLight()
    }
}

void toggleLight() {
    if (!securityPlusActive("light")) return
    send("togglelight", [light: "toggle"])
    runIn(3, "refresh")
}

void toggleRemoteLock() {
    if (!securityPlusActive("remote lock")) return
    send("togglelock", [lock: "toggle"])
    runIn(3, "refresh")
}

private boolean securityPlusActive(String what) {
    if (toInt(state.secv, 0) > 0) return true
    log.warn "${device.displayName}: ${what} control needs Security+ 1.0 or 2.0 selected in OpenGarage"
    return false
}

void rebootDevice() {
    if (httpReady()) httpCommand([reboot: "1"])
    else log.warn "${device.displayName}: reboot needs the OpenGarage IP address and device key"
}

void refresh() {
    if (devIP) httpPoll()
    else logDebug "no OpenGarage IP address set; the next MQTT report arrives within 15 seconds"
}

void ping() { refresh() }

// Sends over exactly one transport. A command must never go out on both, since
// a repeated toggle would reverse the door.
private boolean send(String mqttPayload, Map httpParams) {
    if (mqttLive()) {
        try {
            interfaces.mqtt.publish("${baseTopic()}/IN/STATE".toString(), mqttPayload, 0, false)
            logDebug "sent ${mqttPayload} over MQTT"
            return true
        } catch (e) {
            // It may have gone out, so don't repeat it over HTTP.
            log.error "${device.displayName}: MQTT publish failed: ${e.message}"
            return false
        }
    }
    if (httpReady()) {
        httpCommand(httpParams)
        runIn(3, "pendingPoll")
        return true
    }
    log.error "${device.displayName}: ${mqttPayload} not sent. MQTT is not live and no OpenGarage IP address and device key are set"
    return false
}

// Polls quickly while a command sent over HTTP is in progress
void pendingPoll() {
    httpPoll()
    if (state.pending) runIn(3, "pendingPoll")
}

void commandTimeout() {
    if (!state.pending) return
    String hint = ""
    if (toInt(state.secv, 0) == 0) {
        hint = ". Distance reads ${device.currentValue('distance') ?: 'unknown'} cm; if the door did move, " +
               "check OpenGarage's door threshold and sensor position before sending another command"
    }
    log.warn "${device.displayName}: door did not report ${state.pending} in time (now ${state.rawDoor ?: 'unknown'})${hint}"
    finishCommand("failed")
    renderDoor()
    refresh()
}

private void finishCommand(String result) {
    state.remove("pending")
    state.remove("alreadyThere")
    unschedule("commandTimeout")
    setAttr("commandStatus", result)
}

// ---------- MQTT ----------

private boolean mqttEnabled() { return mqttBroker?.trim() as boolean }

private String baseTopic() {
    // Used exactly as configured: OpenGarage does not add or remove slashes.
    return mqttTopic?.trim() ?: ""
}

private boolean topicValid() {
    String topic = baseTopic()
    if (topic && !topic.contains("#") && !topic.contains("+")) return true
    log.error "${device.displayName}: set the MQTT topic to match OpenGarage (no # or +)"
    setAttr("mqttStatus", "disconnected")
    return false
}

private boolean mqttConnected() {
    try {
        return interfaces.mqtt.isConnected()
    } catch (e) {
        return false
    }
}

// Connected to the broker AND hearing from OpenGarage through it. Being
// connected isn't enough: OpenGarage itself may still be off the broker.
private boolean mqttLive() {
    return mqttEnabled() && mqttConnected() && state.lastMqtt && (now() - (state.lastMqtt as long)) < STALE_MS
}

void connectMqtt() {
    if (!mqttEnabled() || !topicValid() || mqttConnected()) return
    try {
        String uri = "tcp://${mqttBroker.trim()}:${toInt(mqttPort, 1883)}"
        // The client ID must be unique on the broker, or the two clients keep kicking each other off
        interfaces.mqtt.connect(uri, "hubitat-og-${device.deviceNetworkId}".toString(), mqttUser ?: null, mqttPass ?: null)
    } catch (e) {
        mqttLost("connect failed: ${e.message}")
    }
}

private void disconnectMqtt() {
    state.remove("lastMqtt")
    try {
        interfaces.mqtt.disconnect()
    } catch (e) {
        logDebug "MQTT disconnect: ${e.message}"
    }
}

// Called by the hub with connection status changes
void mqttClientStatus(String status) {
    logDebug "MQTT ${status}"
    if (status?.startsWith("Error")) {
        mqttLost(status)
    } else if (status?.contains("succeeded")) {
        interfaces.mqtt.subscribe("${baseTopic()}/OUT/JSON".toString(), 0)
        interfaces.mqtt.subscribe("${baseTopic()}/OUT/STATUS".toString(), 0)
        setAttr("mqttStatus", "connected")
        // Door state isn't retained on the broker, so fetch it now
        if (devIP) httpPoll()
    }
}

private void mqttLost(String reason) {
    if (!mqttEnabled()) return
    if (device.currentValue("mqttStatus") != "disconnected") log.warn "${device.displayName}: MQTT ${reason}"
    state.remove("lastMqtt")
    setAttr("mqttStatus", "disconnected")
    runIn(15, "connectMqtt")
}

void parse(String description) {
    Map msg = interfaces.mqtt.parseMessage(description)
    String payload = msg?.payload
    switch (msg?.topic) {
        case "${baseTopic()}/OUT/JSON".toString():
            Map data = decodeJson(payload)
            if (data != null) {
                state.lastMqtt = now()
                processReport(data)
            }
            break
        case "${baseTopic()}/OUT/STATUS".toString():
            // "offline" is OpenGarage's last will, published by the broker
            if (payload == "offline") {
                state.remove("lastMqtt")
                if (devIP) httpPoll()
                else setHealth("offline")
            }
            break
    }
}

// ---------- HTTP ----------

private boolean httpReady() { return devIP && devPwd }

private int pollSeconds() { return toInt(pollRate, 15) }

void pollLoop() {
    if (mqttEnabled() || pollSeconds() <= 0) return
    runIn(pollSeconds(), "pollLoop")
    httpPoll()
}

private String baseUri() { return "http://${devIP.trim()}:${toInt(devPort, 80)}" }

void httpPoll() {
    if (!devIP) return
    asynchttpGet("pollResponse", [uri: baseUri(), path: "/jc", timeout: 8])
}

void pollResponse(resp, data) {
    if (resp.hasError() || resp.status != 200) {
        logDebug "HTTP poll failed: ${resp.hasError() ? resp.errorMessage : resp.status}"
        if (!mqttLive()) setHealth("offline")
        return
    }
    Map report = decodeJson(resp.data)
    if (report != null) processReport(report)
}

private void httpCommand(Map params) {
    Map query = [dkey: devPwd] + params
    // Firmware 1.2.7 added POST, which keeps the device key out of the URL
    if (toInt(state.fwv, 0) >= 127) {
        String body = query.collect { k, v -> "${k}=${URLEncoder.encode(v.toString(), 'UTF-8')}" }.join("&")
        asynchttpPost("commandResponse", [uri: baseUri(), path: "/cc", timeout: 8,
            requestContentType: "application/x-www-form-urlencoded", body: body])
    } else {
        asynchttpGet("commandResponse", [uri: baseUri(), path: "/cc", query: query, timeout: 8])
    }
}

void commandResponse(resp, data) {
    if (resp.hasError() || resp.status != 200) {
        // No reply doesn't prove the command was lost, so let the timeout decide
        log.warn "${device.displayName}: no confirmation from OpenGarage (${resp.hasError() ? resp.errorMessage : resp.status})"
        return
    }
    int result = toInt(decodeJson(resp.data)?.result, 0)
    if (result == 1) return
    log.error "${device.displayName}: OpenGarage refused the command: ${API_RESULTS[result] ?: "result ${result}"}"
    if (state.pending) {
        finishCommand("failed")
        renderDoor()
    }
}

// Every minute: reconnect MQTT, and poll over HTTP while no reports are arriving
void watchdog() {
    if (mqttEnabled() && !mqttConnected()) connectMqtt()
    if (now() - (state.lastReport as long) < STALE_MS) return
    if (devIP) httpPoll()
    else setHealth("offline")
}

// ---------- State ----------

private void processReport(Map r) {
    if (r.door == null) return
    state.lastReport = now()
    state.fwv = r.fwv
    int secv = toInt(r.secv, 0)
    state.secv = secv
    setHealth("online")

    state.rawDoor = DOOR_STATES[toInt(r.door, 5)] ?: "unknown"
    boolean reached = state.pending && state.rawDoor == state.pending
    // Our last known state was out of date, so the command had something to do
    if (state.pending && !reached) state.alreadyThere = false
    renderDoor()
    if (reached && state.alreadyThere) {
        log.warn "${device.displayName}: OpenGarage already reports the door ${state.rawDoor}, so it ignored the command. " +
                 "If that's wrong, fix its door detection (distance or switch sensor)"
        finishCommand("ignored")
    } else if (reached) {
        finishCommand("confirmed")
    }

    if (r.dist != null) setNumber("distance", toInt(r.dist, 0), Math.max(1, toInt(distanceDelta, 5)), "cm")
    if (r.rssi != null) setNumber("rssi", toInt(r.rssi, 0), 6, "dBm")
    if (r.vehicle != null) setAttr("vehStatus", VEHICLE_STATES[toInt(r.vehicle, 2)] ?: "unknown")
    setAttr("securityPlus", SECURITY_MODES[secv] ?: "unknown")

    if (secv > 0) {
        // The _valid fields are missing on older firmware; treat that as valid
        boolean lightLockValid = toInt(r.light_lock_valid, 1) == 1
        if (r.light != null) setAttr("light", !lightLockValid ? "unknown" : (toInt(r.light, 0) ? "on" : "off"))
        if (r.lock != null) setAttr("remoteLock", !lightLockValid ? "unknown" : (toInt(r.lock, 0) ? "locked" : "unlocked"))
        if (r.obstruct != null) {
            setAttr("obstruction", toInt(r.obstruct_valid, 1) != 1 ? "unknown" : (toInt(r.obstruct, 0) ? "detected" : "clear"))
        }
    }
    if (secv == 2) {
        if (r.recovery_status != null) setAttr("protocolStatus", r.recovery_status.toString())
        String fault = toInt(r.secplus2_counter_fault, 0) ? "rolling code storage" : (toInt(r.control_fault, 0) ? "control disabled" : "none")
        if (fault != "none" && device.currentValue("fault") != fault) log.warn "${device.displayName}: Security+ 2.0 fault: ${fault}"
        setAttr("fault", fault)
    }
}

// Publishes door, doorState and contact from the last report.
// Without Security+, OpenGarage only ever reports open or closed, so while a
// command is pending "door" shows opening/closing. doorState and contact always
// follow the actual report.
private void renderDoor() {
    String raw = state.rawDoor
    if (!raw) return
    setAttr("doorState", raw)
    if (raw != "unknown") setAttr("contact", raw == "closed" ? "closed" : "open")

    String shown = (raw == "stopped") ? "open" : raw
    if (state.pending && raw != state.pending && toInt(state.secv, 0) == 0) {
        shown = (state.pending == "open") ? "opening" : "closing"
    }
    setAttr("door", shown, state.pending ? "digital" : null)
}

private void setHealth(String value) { setAttr("healthStatus", value) }

private void setAttr(String name, String value, String type = null) {
    // true = skip the cache, which can be stale when two callbacks run back to back
    if (device.currentValue(name, true)?.toString() == value) return
    String text = "${device.displayName} ${name} is ${value}"
    if (txtEnable) log.info text
    Map evt = [name: name, value: value, descriptionText: text]
    if (type) evt.type = type
    sendEvent(evt)
}

// Distance and signal jitter constantly; only report meaningful changes
private void setNumber(String name, int value, int delta, String unit) {
    def current = device.currentValue(name)
    if (current != null && Math.abs(value - (current as int)) < delta) return
    sendEvent(name: name, value: value, unit: unit)
}

private Map decodeJson(def text) {
    try {
        def parsed = new JsonSlurper().parseText(text?.toString())
        return parsed instanceof Map ? parsed : null
    } catch (e) {
        log.warn "${device.displayName}: unreadable reply from OpenGarage"
        logDebug "reply was: ${text}"
        return null
    }
}

private int toInt(def value, int fallback) {
    try {
        return value == null || value == "" ? fallback : (value as BigDecimal).intValue()
    } catch (e) {
        return fallback
    }
}

private void logDebug(String msg) {
    if (logEnable) log.debug "${device.displayName}: ${msg}"
}
