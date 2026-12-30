package com.jarrydwafer.meter

/**
 * Sensor facts measured on real phones, for values the camera does not report reliably.
 * Measurements and how they were made are in docs/camera-s24.md.
 */
object CameraProfile {

    /** Black level in raw counts. Falls back to what the camera reports. */
    fun blackLevel(model: String, cameraId: String, iso: Int, reported: Double): Double = reported

    /** Relative brightness falloff by sensor position (1 = none), or null when none is known. */
    fun shadingGain(model: String, cameraId: String): ((Double, Double) -> Double)? = null
}
