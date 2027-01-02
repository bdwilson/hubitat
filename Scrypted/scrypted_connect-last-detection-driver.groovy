/**
 *  Scrypted Connect Last Detection
 *  Version: 0.1.0
 *
 *  Picture of the last thing a Scrypted camera detected. Created by the Scrypted Connect
 *  app for the cameras chosen under "Last Detection pictures". Has the same imageUrl and
 *  refreshRate attributes as Hubitat's Virtual Image device, so it can sit on a dashboard
 *  next to the camera's live picture.
 *
 *  Licensed under the Apache License, Version 2.0
 */
metadata {
    definition(
        name: "Scrypted Connect Last Detection",
        namespace: "brianwilson-hubitat",
        author: "Brian Wilson",
        importUrl: "https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/claude/inspiring-mayer-j6mlti/Scrypted/scrypted_connect-last-detection-driver.groovy"
    ) {
        capability "ImageUrl"
        capability "Sensor"
        capability "Refresh"

        attribute "imageUrl", "string"          // the cloud link if there is one, else the local one; blank until something is detected
        attribute "refreshRate", "number"       // seconds between picture refreshes, for dashboards that honor it
        attribute "snapshotUrl", "string"       // local network link ("none" if unavailable)
        attribute "snapshotUrlCloud", "string"  // link that works from anywhere ("none" unless turned on in the app)
        attribute "objects", "string"           // e.g. "person"
        attribute "labels", "string"            // recognized names (faces/plates), if any
        attribute "score", "number"             // confidence of the detection in the picture
        attribute "detectedAt", "string"
        attribute "pictureSource", "enum", ["detection", "snapshot", "none"]  // Scrypted's own detection frame, or a snapshot taken then
    }
    preferences {
        input "imageRefreshSeconds", "number", title: "Picture refresh rate for dashboards (seconds)", defaultValue: 10, range: "1..86400"
    }
}

def installed() {
    applyLastDetection(null, null)
}

def updated() {
    applyRefreshRate()
}

def refresh() {
    parent.refreshAll()
}

// Called by the parent app. info is null when there's no picture yet. Links contain a secret, so they aren't logged.
void applyLastDetection(Map info, String local) {
    String cloud = info?.snapshotCloudUrl
    update("objects", (info?.classes ?: []).join(", ") ?: "none")
    update("labels", (info?.labels ?: []).join(", ") ?: "none")
    if (info?.score != null) update("score", info.score)
    update("detectedAt", info?.at ? new Date(info.at as Long).format("yyyy-MM-dd HH:mm:ss", location.timeZone) : "none")
    update("pictureSource", info?.source ?: "none")
    update("snapshotUrl", local ?: "none")
    update("snapshotUrlCloud", cloud ?: "none")
    update("imageUrl", cloud ?: local ?: "")   // blank, not "none": dashboards load whatever it holds
    applyRefreshRate()
}

private void applyRefreshRate() {
    update("refreshRate", (settings.imageRefreshSeconds ?: 10) as Integer)
}

private void update(String name, value) {
    if ((device.currentValue(name) ?: "").toString() == value.toString()) return
    sendEvent(name: name, value: value, descriptionText: "${device.displayName} ${name} updated")
}
