package com.mtts.app.util

/** zv-fix98m：以各引擎自己的 speed=1.0 为基准，做相对倍率的语速换算。 */
object SpeedCalibration {

    private val BDTTS_TABLE = arrayOf(
        0.2f to 8.87f, 0.3f to 7.76f, 0.5f to 6.21f, 0.7f to 5.17f, 0.9f to 4.44f, 1.0f to 4.14f
    )
    private val MICROSOFT_TABLE = arrayOf(
        0.05f to 5.66f, 0.2f to 4.95f, 0.4f to 4.24f, 0.5f to 3.97f, 0.7f to 3.49f,
        1.0f to 2.98f, 1.2f to 2.70f, 1.5f to 2.37f
    )
    private val SOUGOU_TABLE = arrayOf(
        0.4f to 8.60f, 0.6f to 7.40f, 0.8f to 6.40f, 1.0f to 5.60f, 1.2f to 5.00f,
        1.5f to 4.40f, 1.8f to 4.00f
    )

    private fun tableOf(code: String): Array<Pair<Float, Float>>? = when (code) {
        "microsoft" -> MICROSOFT_TABLE
        "sougou" -> SOUGOU_TABLE
        "bdetts" -> BDTTS_TABLE
        else -> null
    }

    private fun durationOf(t: Array<Pair<Float, Float>>, s: Float): Float {
        val n = t.size
        if (s <= t[0].first) return t[0].second + (t[1].second - t[0].second) * (s - t[0].first) / (t[1].first - t[0].first)
        if (s >= t[n - 1].first) return t[n - 1].second + (t[n - 1].second - t[n - 2].second) * (s - t[n - 1].first) / (t[n - 1].first - t[n - 2].first)
        for (i in 0 until n - 1) {
            val s0 = t[i].first; val d0 = t[i].second
            val s1 = t[i + 1].first; val d1 = t[i + 1].second
            if (s <= s1) return d0 + (d1 - d0) * (s - s0) / (s1 - s0)
        }
        return t[n - 1].second
    }

    private fun speedForDuration(t: Array<Pair<Float, Float>>, d: Float): Float {
        val n = t.size
        if (d > t[0].second) {
            val sl = (t[1].second - t[0].second) / (t[1].first - t[0].first)
            return (t[0].first + (d - t[0].second) / sl).coerceAtLeast(0.02f)
        }
        if (d < t[n - 1].second) {
            val sl = (t[n - 1].second - t[n - 2].second) / (t[n - 1].first - t[n - 2].first)
            return t[n - 1].first + (d - t[n - 1].second) / sl
        }
        for (i in 0 until n - 1) {
            val s0 = t[i].first; val d0 = t[i].second
            val s1 = t[i + 1].first; val d1 = t[i + 1].second
            if (d <= d0 && d >= d1) return s0 + (s1 - s0) * (d0 - d) / (d0 - d1)
        }
        return t[n - 1].first
    }

    fun calibrate(code: String, speed: Float): Float {
        val t = tableOf(code) ?: return speed
        if (speed <= 0f) return speed
        if (Math.abs(speed - 1f) < 0.001f) return 1f
        val target = durationOf(t, 1f) / speed
        return speedForDuration(t, target).coerceIn(0.02f, 4f)
    }
}