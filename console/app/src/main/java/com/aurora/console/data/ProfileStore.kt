package com.aurora.console.data

import android.content.Context
import com.aurora.console.model.FingerprintProfile
import org.json.JSONObject
import java.io.File

/**
 * 骨架阶段的本地持久化:每个环境一个 JSON 文件,目录 0700。
 * 正式实现替换为 Room + SQLCipher,种子/代理凭据放 KeystoreVault(见 docs/02 §6)。
 */
class ProfileStore(context: Context) {

    private val dir: File = File(context.filesDir, "profiles").apply {
        if (!exists()) mkdirs()
        setReadable(true, true)
        setWritable(true, true)
        setExecutable(true, true)
    }

    fun list(): List<FingerprintProfile> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.mapNotNull { runCatching { FingerprintProfile.fromJson(JSONObject(it.readText())) }.getOrNull() }
            ?.sortedBy { it.name }
            ?: emptyList()

    fun save(profile: FingerprintProfile) {
        val target = File(dir, "${profile.envId}.json")
        val tmp = File(dir, "${profile.envId}.json.tmp")
        tmp.writeText(profile.toJson().toString(2))
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    fun delete(envId: String): Boolean = File(dir, "$envId.json").delete()

    /** 供设置页显示占用(只统计环境 JSON,不含 Vault)。 */
    fun usageBytes(): Long =
        dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
}
