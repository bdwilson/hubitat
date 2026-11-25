/**
 *  X-Sense SBS50 Base Station (Local MQTT)
 *  Version: 0.1.0
 *
 *  Connects to the MQTT broker your X-Sense SBS50 base station publishes to
 *  (e.g. Hubitat's built-in broker) and creates one child device per paired
 *  detector. Everything stays on your LAN; no X-Sense cloud account needed.
 *
 *  Topics used (as published by SBS50 firmware with local MQTT enabled):
 *    xsense/sbs50/<SN>/availability                 online / offline
 *    xsense/sbs50/<SN>/network/state                {"valid","ip_address","wifi_ssid","wifi_rssi"}
 *    xsense/sbs50/<SN>/fire_drill/state             {"state":"ON|OFF","tone","stopReason"}
 *    xsense/sbs50/<SN>/fire_drill/duration/state    "30 sec" ... "5 min"
 *    xsense/sbs50/<SN>/security_mode/state          disarmed / ...
 *    xsense/sbs50/<SN>/station/cmd                  station commands (fire drill)
 *    xsense/sbs50/<SN>/device/<id>/cmd              detector commands (self_test, mute)
 *    xsense/sbs50/<SN>_<id>/self_test/state         self-test result JSON
 *    homeassistant/<component>/<SN>_<id>/<SN>_<id>_<key>/config|state
 *                                                   detector discovery + state
 *
 *  Licensed under the Apache License, Version 2.0
 */
import groovy.json.JsonOutput
import groovy.transform.Field

@Field static final List<String> DURATIONS = ["30 sec", "60 sec", "90 sec", "2 min", "5 min"]
@Field static final Map<String, Integer> DURATION_SECONDS = ["30 sec": 30, "60 sec": 60, "90 sec": 90, "2 min": 120, "5 min": 300]
@Field static final String CHILD_DRIVER = "X-Sense Smoke and CO Alarm"

metadata {
    definition(
        name: "X-Sense SBS50 Base Station",
        namespace: "brianwilson-hubitat",
        author: "Brian Wilson",
        importUrl: "https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/home-page-updated-column-mskwi7/XSense/xsense-sbs50-base-station-driver.groovy"
    ) {
        capability "Initialize"
        capability "Refresh"
        capability "Sensor"
        capability "SignalStrength"

        command "startFireDrill", [[name: "tone", type: "ENUM", constraints: ["smoke", "co"], description: "Alarm tone to sound"]]
        command "stopFireDrill"
        command "setFireDrillDuration", [[name: "duration", type: "ENUM", constraints: ["30 sec", "60 sec", "90 sec", "2 min", "5 min"]]]
        command "disconnect"

        attribute "healthStatus", "enum", ["online", "offline"]
        attribute "mqttStatus", "enum", ["connected", "disconnected"]
        attribute "stationSerial", "string"
        attribute "ipAddress", "string"
        attribute "wifiSsid", "string"
        attribute "fireDrill", "enum", ["on", "off"]
        attribute "fireDrillTone", "string"
        attribute "fireDrillStopReason", "string"
        attribute "fireDrillDuration", "string"
        attribute "securityMode", "string"
        attribute "detectorCount", "number"
    }

    preferences {
        input "brokerHost", "text", title: "MQTT broker IP/hostname", description: "Hubitat's built-in broker: this hub's IP", required: true
        input "brokerPort", "number", title: "MQTT broker port", defaultValue: 1883, required: true
        input "brokerUser", "text", title: "MQTT username", required: false
        input "brokerPassword", "password", title: "MQTT password", required: false
        input "stationSerialPref", "text", title: "Base station serial (optional)",
              description: "e.g. SBS5024B98F6F. Blank = use the first base station seen. Set it if you have more than one.", required: false
        input "autoCreateChildren", "bool", title: "Create child devices for new detectors automatically", defaultValue: true
        input "txtEnable", "bool", title: "Enable description text logging", defaultValue: true
        input "logEnable", "bool", title: "Enable debug logging (turns off after 30 minutes)", defaultValue: false
    }
}

// ---------------------------------------------------------------- lifecycle

def installed() {
    sendEvent(name: "mqttStatus", value: "disconnected")
    sendEvent(name: "healthStatus", value: "offline")
}

def updated() {
    unschedule()
    if (logEnable) runIn(1800, "logsOff")
    if (stationSerialPref) state.stationSerial = stationSerialPref.trim().toUpperCase()
    initialize()
}

def initialize() {
    state.reconnectDelay = state.reconnectDelay ?: 5
    connect()
}

def refresh() {
    // State topics are retained on the broker; resubscribing replays them.
    if (interfaces.mqtt.isConnected()) {
        subscribeAll()
    } else {
        connect()
    }
}

def logsOff() {
    device.updateSetting("logEnable", [value: "false", type: "bool"])
    log.info "${device.displayName}: debug logging disabled"
}

def uninstalled() {
    disconnect()
}

// ---------------------------------------------------------------- MQTT connection

private void connect() {
    if (!brokerHost) {
        log.warn "${device.displayName}: set the MQTT broker host in Preferences"
        return
    }
    try {
        if (interfaces.mqtt.isConnected()) interfaces.mqtt.disconnect()
    } catch (e) { /* not connected */ }

    // Keep the client ID short: some brokers reject long IDs ("identifier rejected").
    String clientId = "hubxs${device.id}"
    String url = "tcp://${brokerHost.trim()}:${(brokerPort ?: 1883) as int}"
    logDebug "connecting to ${url} as ${clientId}"
    try {
        interfaces.mqtt.connect(url, clientId, brokerUser ?: null, brokerPassword ?: null)
        pauseExecution(500)
        if (interfaces.mqtt.isConnected()) onConnected()
    } catch (e) {
        log.error "${device.displayName}: MQTT connect to ${url} failed: ${e.message}"
        sendEvent(name: "mqttStatus", value: "disconnected")
        scheduleReconnect()
    }
}

def disconnect() {
    unschedule("reconnect")
    try {
        interfaces.mqtt.disconnect()
    } catch (e) { /* ignore */ }
    sendEvent(name: "mqttStatus", value: "disconnected")
}

private void onConnected() {
    state.reconnectDelay = 5
    unschedule("reconnect")
    if (device.currentValue("mqttStatus") != "connected") {
        logInfo "MQTT connected"
        sendEvent(name: "mqttStatus", value: "connected")
    }
    subscribeAll()
}

private void subscribeAll() {
    interfaces.mqtt.subscribe("xsense/sbs50/#", 1)
    // Detector discovery/state lives under the Home Assistant discovery prefix.
    interfaces.mqtt.subscribe("homeassistant/binary_sensor/#", 1)
    interfaces.mqtt.subscribe("homeassistant/sensor/#", 1)
    interfaces.mqtt.subscribe("homeassistant/button/#", 1)
}

private void scheduleReconnect() {
    Integer delay = (state.reconnectDelay ?: 5) as Integer
    logDebug "reconnecting in ${delay}s"
    runIn(delay, "reconnect")
    state.reconnectDelay = Math.min(delay * 2, 300)
}

def reconnect() {
    connect()
}

def mqttClientStatus(String status) {
    logDebug "mqttClientStatus: ${status}"
    if (status?.startsWith("Status: Connection succeeded")) {
        onConnected()
    } else if (status?.toLowerCase()?.contains("error") || status?.toLowerCase()?.contains("lost")) {
        log.warn "${device.displayName}: MQTT ${status}"
        sendEvent(name: "mqttStatus", value: "disconnected")
        scheduleReconnect()
    }
}

// ---------------------------------------------------------------- incoming messages

def parse(String description) {
    Map msg = interfaces.mqtt.parseMessage(description)
    String topic = msg?.topic
    String payload = msg?.payload
    if (!topic) return
    if (payload == null || payload.trim() == "") return   // retained-message deletions
    logDebug "${topic} -> ${payload.replaceAll(/\s+/, ' ')}"

    List<String> parts = topic.tokenize("/")
    try {
        if (parts[0] == "xsense") {
            handleXsenseTopic(parts, payload.trim())
        } else if (parts[0] == "homeassistant" && parts.size() >= 5) {
            handleDiscoveryTopic(parts, payload.trim())
        }
    } catch (e) {
        log.warn "${device.displayName}: failed to handle ${topic}: ${e.message}"
    }
}

private void handleXsenseTopic(List<String> parts, String payload) {
    // xsense/sbs50/<id>/<rest...>
    if (parts.size() < 4) return
    String id = parts[2]
    String rest = parts.subList(3, parts.size()).join("/")
    String serial = id.contains("_") ? id.substring(0, id.indexOf("_")) : id
    if (!acceptStation(serial)) return

    if (id.contains("_")) {
        // Per-detector topic, e.g. <SN>_<devId>/self_test/state
        String devId = id.substring(id.indexOf("_") + 1)
        if (rest == "self_test/state") {
            def child = getOrCreateChild(serial, devId, null, null)
            child?.parseSelfTest(parseJson(payload))
        }
        return
    }

    switch (rest) {
        case "availability":
            String v = payload == "online" ? "online" : "offline"
            if (device.currentValue("healthStatus") != v) logInfo "base station is ${v}"
            sendEvent(name: "healthStatus", value: v)
            break
        case "network/state":
            Map n = parseJson(payload)
            if (n.valid == false) break
            if (n.ip_address != null) sendEvent(name: "ipAddress", value: n.ip_address)
            if (n.wifi_ssid != null) sendEvent(name: "wifiSsid", value: n.wifi_ssid)
            if (n.wifi_rssi != null) sendEvent(name: "rssi", value: n.wifi_rssi as Integer, unit: "dBm")
            break
        case "fire_drill/state":
            Map f = parseJson(payload)
            String v = (f.state?.toString()?.toUpperCase() == "ON") ? "on" : "off"
            if (device.currentValue("fireDrill") != v) logInfo "fire drill ${v}"
            sendEvent(name: "fireDrill", value: v)
            if (f.tone != null) sendEvent(name: "fireDrillTone", value: f.tone)
            if (f.stopReason != null) sendEvent(name: "fireDrillStopReason", value: f.stopReason)
            break
        case "fire_drill/duration/state":
            sendEvent(name: "fireDrillDuration", value: payload)
            break
        case "security_mode/state":
            sendEvent(name: "securityMode", value: payload)
            break
        default:
            break   // cmd topics, fire_drill/availability, etc.
    }
}

private void handleDiscoveryTopic(List<String> parts, String payload) {
    // homeassistant/<component>/<nodeId>/<objectId>/<config|state>
    String nodeId = parts[2]
    String objectId = parts[3]
    String kind = parts[4]
    if (!nodeId.contains("_")) return                 // station entities come via xsense/ topics
    String serial = nodeId.substring(0, nodeId.indexOf("_"))
    if (!serial.startsWith("SBS") || !acceptStation(serial)) return
    String devId = nodeId.substring(nodeId.indexOf("_") + 1)
    if (!objectId.startsWith(nodeId + "_")) return
    String key = objectId.substring(nodeId.length() + 1)

    if (kind == "config") {
        Map cfg = parseJson(payload)
        getOrCreateChild(serial, devId, cfg.device?.model, cfg.device?.sw_version)
    } else if (kind == "state") {
        def child = getOrCreateChild(serial, devId, null, null)
        if (!child) return
        String value
        if (payload.startsWith("{")) {
            value = parseJson(payload).status?.toString()
        } else {
            value = payload
        }
        if (value != null) child.parseState(key, value)
    }
}

private boolean acceptStation(String serial) {
    if (!serial) return false
    String wanted = state.stationSerial
    if (!wanted) {
        state.stationSerial = serial
        sendEvent(name: "stationSerial", value: serial)
        logInfo "using base station ${serial}"
        return true
    }
    if (device.currentValue("stationSerial") != wanted) sendEvent(name: "stationSerial", value: wanted)
    return serial.equalsIgnoreCase(wanted)
}

// ---------------------------------------------------------------- children

private String childDni(String serial, String devId) {
    return "xsense-${serial}_${devId}"
}

private getOrCreateChild(String serial, String devId, String model, String swVersion) {
    String dni = childDni(serial, devId)
    def child = getChildDevice(dni)
    if (!child) {
        if (autoCreateChildren == false) return null
        String label = "X-Sense ${model ?: 'Alarm'} ${devId}"
        try {
            child = addChildDevice("brianwilson-hubitat", CHILD_DRIVER, dni,
                                   [name: "X-Sense ${model ?: 'Alarm'}", label: label, isComponent: false])
            logInfo "created child device ${label}"
            sendEvent(name: "detectorCount", value: getChildDevices().size())
        } catch (e) {
            log.error "${device.displayName}: could not create child ${label} — is the '${CHILD_DRIVER}' driver installed? ${e.message}"
            return null
        }
        child.updateDataValue("deviceId", devId)
        child.updateDataValue("stationSerial", serial)
    }
    if (model && child.getDataValue("model") != model) child.updateDataValue("model", model)
    if (swVersion && child.getDataValue("firmware") != swVersion) child.updateDataValue("firmware", swVersion)
    return child
}

// ---------------------------------------------------------------- commands

def startFireDrill(String tone = "smoke") {
    String t = (tone in ["smoke", "co"]) ? tone : "smoke"
    logInfo "starting fire drill (${t})"
    publishStation("fire_drill", [action: "start", alarmType: t])
}

def stopFireDrill() {
    logInfo "stopping fire drill"
    publishStation("fire_drill", [action: "stop"])
}

def setFireDrillDuration(String duration) {
    Integer secs = DURATION_SECONDS[duration]
    if (secs == null) {
        log.warn "${device.displayName}: unknown fire drill duration '${duration}'"
        return
    }
    publishStation("fire_drill_duration", [durationS: secs])
}

// Called by children.
void childCommand(String devId, String cmd) {
    String serial = state.stationSerial
    if (!serial) {
        log.warn "${device.displayName}: no base station seen yet; cannot send ${cmd}"
        return
    }
    publish("xsense/sbs50/${serial}/device/${devId}/cmd", cmd, [:])
}

private void publishStation(String cmd, Map params) {
    String serial = state.stationSerial
    if (!serial) {
        log.warn "${device.displayName}: no base station seen yet; cannot send ${cmd}"
        return
    }
    publish("xsense/sbs50/${serial}/station/cmd", cmd, params)
}

private void publish(String topic, String cmd, Map params) {
    if (!interfaces.mqtt.isConnected()) {
        log.warn "${device.displayName}: MQTT not connected; ${cmd} not sent"
        return
    }
    String body = JsonOutput.toJson([requestId: "hubitat-${now()}", cmd: cmd, params: params])
    logDebug "publish ${topic} ${body}"
    interfaces.mqtt.publish(topic, body, 1, false)
}

// ---------------------------------------------------------------- logging

private void logInfo(String msg) {
    if (txtEnable != false) log.info "${device.displayName}: ${msg}"
}

private void logDebug(String msg) {
    if (logEnable) log.debug "${device.displayName}: ${msg}"
}
