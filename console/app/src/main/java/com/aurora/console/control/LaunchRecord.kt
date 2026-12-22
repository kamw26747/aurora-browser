package com.aurora.console.control

import org.json.JSONObject

/**
 * 一个环境的最近一次启动记录(由 Console 在发起启动时写入,内核自检页回报后补齐读数)。
 * 用于详情页状态:未启动 / 启动中 / 已启动(自检通过)。
 */
data class LaunchRecord(
    val envId: String,
    val launchedAt: Long,
    val slot: Int,
    val reportedAt: Long,
    val selfTest: Boolean,
    val summary: Map<String, String>,
) {
    val reported: Boolean get() = reportedAt > 0

    fun toJson(): String {
        val o = JSONObject()
        o.put("envId", envId)
        o.put("launchedAt", launchedAt)
        o.put("slot", slot)
        o.put("reportedAt", reportedAt)
        o.put("selfTest", selfTest)
        val s = JSONObject()
        summary.forEach { (k, v) -> s.put(k, v) }
        o.put("summary", s)
        return o.toString()
    }

    companion object {
        fun fromJson(text: String): LaunchRecord? = runCatching {
            val o = JSONObject(text)
            val summary = LinkedHashMap<String, String>()
            o.optJSONObject("summary")?.let { s ->
                val keys = s.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    summary[k] = s.optString(k)
                }
            }
            LaunchRecord(
                envId = o.optString("envId"),
                launchedAt = o.optLong("launchedAt"),
                slot = o.optInt("slot", 0),
                reportedAt = o.optLong("reportedAt"),
                selfTest = o.optBoolean("selfTest", false),
                summary = summary,
            )
        }.getOrNull()
    }
}
