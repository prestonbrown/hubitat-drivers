/**
 *  Aqara Zigbee Dimmer
 *
 *  Custom Hubitat driver for Aqara Zigbee Dimmers
 *  Tested with: H2 US (WS-K05E) - lumi.switch.agl007
 *  May work with other Aqara dimmers using cluster 0xFCC0
 *
 *  Features:
 *  - On/Off control via standard ZCL cluster 0x0006
 *  - Dimming via standard ZCL cluster 0x0008
 *  - Button events (pushed, held, double-tap, released)
 *  - Power monitoring (watts, voltage, energy)
 *  - Device temperature reporting
 *  - Health check / online status
 *
 *  Author: Claude (Anthropic) for Preston
 *  Date: 2024-12-30
 *  
 *  Based on techniques from Markus Liljergren and kkossev's Hubitat drivers
 *
 *  Licensed under the Apache License, Version 2.0
 */

import hubitat.device.HubMultiAction
import hubitat.device.Protocol
import hubitat.helper.HexUtils
import hubitat.zigbee.zcl.DataType
import groovy.transform.Field

@Field static final String VERSION = "1.0.0"
@Field static final String DRIVER_NAME = "Aqara Zigbee Dimmer"

// Cluster constants
@Field static final Integer CLUSTER_BASIC = 0x0000
@Field static final Integer CLUSTER_ON_OFF = 0x0006
@Field static final Integer CLUSTER_LEVEL = 0x0008
@Field static final Integer CLUSTER_MULTISTATE = 0x0012
@Field static final Integer CLUSTER_ELECTRICAL = 0x0B04
@Field static final Integer CLUSTER_AQARA = 0xFCC0
@Field static final Integer AQARA_MFR_CODE = 0x115F

// Aqara FCC0 attribute IDs
@Field static final Integer ATTR_STRUCT = 0x00F7

// Xiaomi struct tags (for 0x00F7 blob parsing)
@Field static final Map XIAOMI_TAGS = [
    0x03: 'deviceTemperature',
    0x05: 'rssi',
    0x06: 'lqi',
    0x64: 'onOff',
    0x65: 'brightness',
    0x95: 'power',
    0x96: 'voltage',
    0x97: 'current',
    0x98: 'energy'
]

metadata {
    definition(
        name: DRIVER_NAME,
        namespace: "custom",
        author: "Claude",
        singleThreaded: true
    ) {
        capability "Switch"
        capability "SwitchLevel"
        capability "ChangeLevel"
        capability "Light"
        capability "Configuration"
        capability "Refresh"
        capability "PowerMeter"
        capability "EnergyMeter"
        capability "VoltageMeasurement"
        capability "TemperatureMeasurement"
        capability "PushableButton"
        capability "HoldableButton"
        capability "DoubleTapableButton"
        capability "ReleasableButton"
        capability "HealthCheck"

        attribute "healthStatus", "enum", ["online", "offline"]
        attribute "lastCheckin", "string"
        attribute "driverVersion", "string"

        // Aqara Dimmer fingerprints
        fingerprint profileId: "0104", inClusters: "0000,0003,0004,0005,0006,0008,FCC0", outClusters: "0019", manufacturer: "Aqara", model: "lumi.switch.agl007", deviceJoinName: "Aqara Dimmer H2 US"
        fingerprint profileId: "0104", endpointId: "01", manufacturer: "Aqara", model: "lumi.switch.agl007", deviceJoinName: "Aqara Dimmer H2 US"
        // Add more Aqara dimmer models here as tested
    }

    preferences {
        input name: "logEnable", type: "bool", title: "Enable debug logging", defaultValue: false
        input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
        input name: "transitionTime", type: "decimal", title: "Default transition time (seconds)", defaultValue: 1.0, range: "0..10"
        input name: "healthCheckInterval", type: "enum", title: "Health check interval", options: [
            "10": "10 minutes",
            "15": "15 minutes",
            "30": "30 minutes",
            "60": "1 hour",
            "180": "3 hours"
        ], defaultValue: "60"
    }
}

// ==================== LIFECYCLE ====================

void installed() {
    log.info "${device.displayName}: Installed"
    
    // Set manufacturer (Aqara doesn't always respond to Basic cluster reads)
    updateDataValue("manufacturer", "Aqara")
    
    sendEvent(name: "numberOfButtons", value: 3)
    sendEvent(name: "driverVersion", value: VERSION)
    sendEvent(name: "healthStatus", value: "online")
    initialize()
}

void updated() {
    log.info "${device.displayName}: Preferences updated"
    sendEvent(name: "driverVersion", value: VERSION)
    initialize()
    if (logEnable) {
        log.info "${device.displayName}: Debug logging will auto-disable in 30 minutes"
        runIn(1800, "logsOff")
    }
}

void initialize() {
    unschedule()
    scheduleHealthCheck()
    runIn(2, "configure")
}

List<String> configure() {
    log.info "${device.displayName}: Configuring device bindings"
    
    // Set manufacturer (Aqara doesn't always respond to Basic cluster reads)
    updateDataValue("manufacturer", "Aqara")
    
    List<String> cmds = []
    
    // Bind On/Off and Level clusters to all known endpoints
    // Device endpoints: 0x01, 0x02, 0x03, 0x15, 0x47, 0x48
    ["01", "02", "03", "15", "47", "48"].each { ep ->
        cmds += "zdo bind 0x${device.deviceNetworkId} 0x${ep} 0x01 0x0006 {${device.zigbeeId}} {}"
        cmds += "zdo bind 0x${device.deviceNetworkId} 0x${ep} 0x01 0x0008 {${device.zigbeeId}} {}"
    }
    
    // Configure reporting
    cmds += zigbee.onOffConfig()
    cmds += zigbee.levelConfig()
    
    runIn(5, "refresh")
    return delayBetween(cmds, 250)
}

List<String> refresh() {
    log.info "${device.displayName}: Refreshing"
    
    List<String> cmds = []
    String mfr = intToHex(AQARA_MFR_CODE, 2)
    
    // Read from endpoint 0x01
    cmds += "he rattr 0x${device.deviceNetworkId} 0x01 0x0006 0x0000 {}"  // On/Off state
    cmds += "he rattr 0x${device.deviceNetworkId} 0x01 0x0008 0x0000 {}"  // Level
    cmds += "he rattr 0x${device.deviceNetworkId} 0x01 0xFCC0 0x00F7 {${mfr}}"  // Aqara struct
    
    return delayBetween(cmds, 500)
}

// ==================== COMMANDS ====================

List<String> on() {
    logTxt "Turning on"
    return ["he cmd 0x${device.deviceNetworkId} 0x01 0x0006 0x01 {}"]
}

List<String> off() {
    logTxt "Turning off"
    return ["he cmd 0x${device.deviceNetworkId} 0x01 0x0006 0x00 {}"]
}

List<String> setLevel(level, duration = null) {
    level = Math.max(0, Math.min(100, level as Integer))
    logTxt "Setting level to ${level}%"
    
    Integer levelValue = Math.round(level * 2.54).intValue()
    levelValue = Math.min(254, levelValue)
    
    Integer trans = duration != null ? (duration * 10).intValue() : ((transitionTime ?: 1) * 10).intValue()
    
    String levelHex = intToHex(levelValue, 1)
    String transLo = intToHex(trans & 0xFF, 1)
    String transHi = intToHex((trans >> 8) & 0xFF, 1)
    
    return ["he cmd 0x${device.deviceNetworkId} 0x01 0x0008 0x04 {${levelHex} ${transLo}${transHi}}"]
}

List<String> startLevelChange(String direction) {
    logTxt "Starting level change: ${direction}"
    Integer mode = (direction == "up") ? 0x00 : 0x01
    return ["he cmd 0x${device.deviceNetworkId} 0x01 0x0008 0x01 {${intToHex(mode, 1)} 32}"]
}

List<String> stopLevelChange() {
    logTxt "Stopping level change"
    return ["he cmd 0x${device.deviceNetworkId} 0x01 0x0008 0x03 {}"]
}

// ==================== PARSE ====================

void parse(String description) {
    checkHealth()
    
    Map descMap
    try {
        descMap = zigbee.parseDescriptionAsMap(description)
    } catch (e) {
        log.warn "${device.displayName}: Failed to parse: ${description}"
        return
    }
    
    if (!descMap) return
    
    Integer clusterInt = descMap.clusterInt ?: (descMap.cluster ? Integer.parseInt(descMap.cluster, 16) : null)
    if (clusterInt == null) return
    
    logDebug "Received cluster: 0x${intToHex(clusterInt, 2)}, endpoint: ${descMap.sourceEndpoint ?: descMap.endpoint}"
    
    switch (clusterInt) {
        case CLUSTER_BASIC:
            parseBasicCluster(descMap)
            break
        case CLUSTER_ON_OFF:
            parseOnOffCluster(descMap)
            break
        case CLUSTER_LEVEL:
            parseLevelCluster(descMap)
            break
        case CLUSTER_MULTISTATE:
            parseMultistateInput(descMap)
            break
        case CLUSTER_ELECTRICAL:
            parseElectricalMeasurement(descMap)
            break
        case CLUSTER_AQARA:
            parseAqaraCluster(descMap)
            break
        case 0x8021:  // Bind response
            logDebug "Bind response received"
            break
        default:
            logDebug "Unhandled cluster: 0x${intToHex(clusterInt, 2)}"
    }
}

void parseOnOffCluster(Map descMap) {
    if (descMap.attrId == "0000" && descMap.value != null) {
        String value = (descMap.value == "01") ? "on" : "off"
        logTxt "Switch is ${value}"
        sendEvent(name: "switch", value: value, type: "physical")
    }
}

void parseBasicCluster(Map descMap) {
    if (descMap.attrId == null || descMap.value == null) return
    
    Integer attrInt = Integer.parseInt(descMap.attrId, 16)
    
    switch (attrInt) {
        case 0x0000:  // ZCL Version
            logDebug "ZCL Version: ${descMap.value}"
            break
        case 0x0001:  // Application Version
            String appVersion = descMap.value
            logDebug "Application Version: ${appVersion}"
            updateDataValue("application", appVersion)
            break
        case 0x0004:  // Manufacturer Name
            String manufacturer = hexToString(descMap.value)
            log.info "${device.displayName}: Manufacturer: ${manufacturer}"
            updateDataValue("manufacturer", manufacturer)
            break
        case 0x0005:  // Model Identifier
            String model = hexToString(descMap.value)
            log.info "${device.displayName}: Model: ${model}"
            updateDataValue("model", model)
            break
    }
}

void parseLevelCluster(Map descMap) {
    if (descMap.attrId == "0000" && descMap.value != null) {
        Integer rawLevel = Integer.parseInt(descMap.value, 16)
        Integer level = Math.round(rawLevel / 2.55).intValue()
        level = Math.max(0, Math.min(100, level))
        logTxt "Level is ${level}%"
        sendEvent(name: "level", value: level, unit: "%", type: "physical")
    }
}

void parseMultistateInput(Map descMap) {
    // Button events from cluster 0x0012
    if (descMap.attrId == "0055" && descMap.value != null) {
        String endpoint = descMap.sourceEndpoint ?: descMap.endpoint
        Integer buttonNum = endpoint == "01" ? 1 : (endpoint == "02" ? 2 : 3)
        Integer actionValue = Integer.parseInt(descMap.value, 16)
        
        String action
        switch (actionValue) {
            case 0: action = "released"; break
            case 1: action = "pushed"; break
            case 2: action = "doubleTapped"; break
            case 255: action = "held"; break
            default: action = "pushed"
        }
        
        logTxt "Button ${buttonNum} ${action}"
        sendEvent(name: action, value: buttonNum, isStateChange: true, type: "physical")
    }
}

void parseElectricalMeasurement(Map descMap) {
    if (descMap.attrId == null || descMap.value == null) return
    
    Integer attrInt = Integer.parseInt(descMap.attrId, 16)
    Integer rawValue = Integer.parseInt(descMap.value, 16)
    
    switch (attrInt) {
        case 0x0505:  // RMS Voltage
            BigDecimal voltage = rawValue / 10.0
            logTxt "Voltage: ${voltage}V"
            sendEvent(name: "voltage", value: voltage, unit: "V")
            break
        case 0x0508:  // RMS Current
            BigDecimal current = rawValue / 1000.0
            logDebug "Current: ${current}A"
            break
        case 0x050B:  // Active Power
            logTxt "Power: ${rawValue}W"
            sendEvent(name: "power", value: rawValue, unit: "W")
            break
    }
}

void parseAqaraCluster(Map descMap) {
    if (descMap.attrId == null) return
    
    Integer attrInt = Integer.parseInt(descMap.attrId, 16)
    
    if (attrInt == ATTR_STRUCT && descMap.value) {
        parseXiaomiStruct(descMap.value)
    }
}

void parseXiaomiStruct(String hexValue) {
    logDebug "Parsing Xiaomi struct: ${hexValue.take(40)}..."
    
    try {
        byte[] bytes = HexUtils.hexStringToByteArray(hexValue)
        int pos = 0
        
        while (pos < bytes.length - 2) {
            int tag = bytes[pos++] & 0xFF
            int dataType = bytes[pos++] & 0xFF
            
            def value = null
            int length = 0
            
            switch (dataType) {
                case 0x10:  // Boolean
                    value = bytes[pos++] != 0
                    break
                case 0x18:  // Bitmap8
                case 0x20:  // Uint8
                    value = bytes[pos++] & 0xFF
                    break
                case 0x21:  // Uint16
                    value = ((bytes[pos++] & 0xFF) | ((bytes[pos++] & 0xFF) << 8))
                    break
                case 0x23:  // Uint32
                    value = ((bytes[pos++] & 0xFF) | ((bytes[pos++] & 0xFF) << 8) |
                            ((bytes[pos++] & 0xFF) << 16) | ((bytes[pos++] & 0xFF) << 24)) & 0xFFFFFFFFL
                    break
                case 0x28:  // Int8
                    value = bytes[pos++]
                    break
                case 0x29:  // Int16
                    value = (short)((bytes[pos++] & 0xFF) | ((bytes[pos++] & 0xFF) << 8))
                    break
                case 0x39:  // Float
                    int bits = ((bytes[pos++] & 0xFF) | ((bytes[pos++] & 0xFF) << 8) |
                               ((bytes[pos++] & 0xFF) << 16) | ((bytes[pos++] & 0xFF) << 24))
                    value = Float.intBitsToFloat(bits)
                    break
                case 0x41:  // Octet string
                case 0x42:  // Char string
                    length = bytes[pos++] & 0xFF
                    pos += length
                    continue
                default:
                    return
            }
            
            String tagName = XIAOMI_TAGS[tag] ?: "tag_${String.format('%02X', tag)}"
            
            switch (tag) {
                case 0x03:  // Device temperature
                    sendEvent(name: "temperature", value: value, unit: "°C")
                    logDebug "Device temperature: ${value}°C"
                    break
                case 0x95:  // Power
                    BigDecimal power = (value as BigDecimal).setScale(1, BigDecimal.ROUND_HALF_UP)
                    sendEvent(name: "power", value: power, unit: "W")
                    logDebug "Power: ${power}W"
                    break
                case 0x96:  // Voltage
                    BigDecimal voltage = ((value as BigDecimal) / 10).setScale(1, BigDecimal.ROUND_HALF_UP)
                    sendEvent(name: "voltage", value: voltage, unit: "V")
                    logDebug "Voltage: ${voltage}V"
                    break
                case 0x98:  // Energy
                    BigDecimal energy = ((value as BigDecimal) / 1000).setScale(3, BigDecimal.ROUND_HALF_UP)
                    sendEvent(name: "energy", value: energy, unit: "kWh")
                    logDebug "Energy: ${energy}kWh"
                    break
            }
        }
    } catch (e) {
        logDebug "Struct parse error: ${e.message}"
    }
}

// ==================== HEALTH CHECK ====================

void scheduleHealthCheck() {
    Integer interval = (healthCheckInterval ?: "60") as Integer
    switch (interval) {
        case 10: runEvery10Minutes("healthCheck"); break
        case 15: runEvery15Minutes("healthCheck"); break
        case 30: runEvery30Minutes("healthCheck"); break
        case 60: runEvery1Hour("healthCheck"); break
        case 180: runEvery3Hours("healthCheck"); break
        default: runEvery1Hour("healthCheck")
    }
}

void healthCheck() {
    Integer timeout = ((healthCheckInterval ?: "60") as Integer) * 2 * 60
    String lastCheckin = device.currentValue("lastCheckin")
    
    if (lastCheckin) {
        Date lastDate = Date.parse("yyyy-MM-dd HH:mm:ss", lastCheckin)
        Integer elapsed = ((now() - lastDate.time) / 1000).intValue()
        
        if (elapsed > timeout) {
            if (device.currentValue("healthStatus") != "offline") {
                sendEvent(name: "healthStatus", value: "offline")
                log.warn "${device.displayName}: Device is offline (no response for ${elapsed}s)"
            }
        }
    }
}

void checkHealth() {
    String timestamp = new Date().format("yyyy-MM-dd HH:mm:ss")
    sendEvent(name: "lastCheckin", value: timestamp)
    
    if (device.currentValue("healthStatus") != "online") {
        sendEvent(name: "healthStatus", value: "online")
        log.info "${device.displayName}: Device is back online"
    }
}

void ping() {
    refresh()
}

// ==================== UTILITIES ====================

String intToHex(Integer value, Integer width) {
    return HexUtils.integerToHexString(value, width)
}

String hexToString(String hex) {
    if (hex == null || hex.length() == 0) return ""
    StringBuilder sb = new StringBuilder()
    for (int i = 0; i < hex.length(); i += 2) {
        int charCode = Integer.parseInt(hex.substring(i, i + 2), 16)
        if (charCode > 0) sb.append((char) charCode)
    }
    return sb.toString()
}

void logDebug(String msg) {
    if (logEnable) log.debug "${device.displayName}: ${msg}"
}

void logTxt(String msg) {
    if (txtEnable) log.info "${device.displayName}: ${msg}"
}

void logsOff() {
    log.info "${device.displayName}: Debug logging disabled"
    device.updateSetting("logEnable", [value: "false", type: "bool"])
}
