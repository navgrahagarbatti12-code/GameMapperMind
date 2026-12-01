package com.nanomindexplorer.gamemappermind

import org.json.JSONObject

/**
 * Read gyro settings from a profile root object. New profiles carry a "gyro" object; older ones
 * only have the legacy top-level gyroSensitivity (0 = off), which maps to enabled + always-on.
 * Shared by the mapping engine and the gyro test/preview so both interpret a profile identically.
 */
fun parseGyroConfig(root: JSONObject): GyroConfig {
    val g = root.optJSONObject("gyro")
    if (g == null) {
        val legacy = root.optDouble("gyroSensitivity", 0.0).toFloat().coerceIn(0f, 10f)
        return GyroConfig(
            enabled = legacy > 0f,
            sensitivityX = legacy,
            sensitivityY = legacy,
            invertX = root.optBoolean("gyroInvertX", false),
            invertY = root.optBoolean("gyroInvertY", false),
            deadzone = root.optDouble("gyroDeadzone", 0.02).toFloat().coerceIn(0f, 1f)
        )
    }
    return parseGyroConfigObject(g)
}

fun parseGyroConfigObject(g: JSONObject): GyroConfig {
    val mode = g.optString("activationMode", GyroConfig.MODE_ALWAYS)
    val bias = g.optJSONObject("bias")
    return GyroConfig(
        enabled = g.optBoolean("enabled", false),
        sensitivityX = g.optDouble("sensitivityX", 1.0).toFloat().coerceIn(0f, 10f),
        sensitivityY = g.optDouble("sensitivityY", 1.0).toFloat().coerceIn(0f, 10f),
        smoothing = g.optDouble("smoothing", 0.25).toFloat().coerceIn(0f, 0.95f),
        filterStrength = g.optDouble("filterStrength", 0.4).toFloat().coerceIn(0f, 1f),
        deadzone = g.optDouble("deadzone", 0.02).toFloat().coerceIn(0f, 1f),
        invertX = g.optBoolean("invertX", false),
        invertY = g.optBoolean("invertY", false),
        activationMode = if (mode in GyroConfig.MODES) mode else GyroConfig.MODE_ALWAYS,
        activationButton = g.optString("activationButton", ""),
        activationMappingId = g.optString("activationMappingId", ""),
        biasX = bias?.optDouble("x", 0.0)?.toFloat() ?: 0f,
        biasY = bias?.optDouble("y", 0.0)?.toFloat() ?: 0f,
        biasZ = bias?.optDouble("z", 0.0)?.toFloat() ?: 0f
    )
}
