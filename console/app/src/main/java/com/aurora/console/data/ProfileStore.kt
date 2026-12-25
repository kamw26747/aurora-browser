package com.aurora.console.data

import android.content.Context
import com.aurora.console.env.AuroraEnvPaths
import com.aurora.console.env.EnvWriter
import com.aurora.console.model.FingerprintProfile
import com.aurora.console.vault.ProxyCredentialVault
import com.aurora.console.vault.ProxyCredentials
import org.json.JSONObject
import java.io.File

/**
 * 骨架阶段的本地持久化:每个环境一个 JSON 文件,目录 0700;同时把内核要读的开关清单
 * `AuroraEnvs/<envId>/aurora-env.switches` 一并写出(见 EnvWriter,种子由 KeystoreVault
 * 里的主种子按 envId 派生,JSON 里只留 seed_ref)。
 * 正式实现替换为 Room + SQLCipher(见 docs/02 §6)。
 */
class ProfileStore(context: Context) {

    private val envWriter = EnvWriter(context)
    private val proxyVault = ProxyCredentialVault(context)

    private val dir: File = File(context.filesDir, "profiles").apply {
        if (!exists()) mkdirs()
        setReadable(true, true)
        setWritable(true, true)
        setExecutable(true, true)
    }

    fun list(): List<FingerprintProfile> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.mapNotNull { runCatching { FingerprintProfile.fromJson(JSONObject(it.readText())) }.getOrNull() }
            // envId 非法(手改 JSON / 旧数据被污染)的环境直接不列出:它无法安全落盘或启动。
            ?.filter { AuroraEnvPaths.isValidEnvId(it.envId) }
            ?.sortedBy { it.name }
            ?: emptyList()

    fun save(profile: FingerprintProfile) {
        // envId 同时是文件名与内核目录名:写盘前必须严格校验,杜绝 `../` 之类的路径穿越。
        AuroraEnvPaths.envIdError(profile.envId)?.let { throw IllegalArgumentException(it) }
        val target = File(dir, "${profile.envId}.json")
        val tmp = File(dir, "${profile.envId}.json.tmp")
        tmp.writeText(profile.toJson().toString(2))
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
        // 内核按 (路径, mtime) 缓存清单;每次保存都重写清单与 mtime,revision 变化随即生效。
        envWriter.write(profile)
    }

    /**
     * 0038:读取/写入某环境的代理账号密码。凭据不写进 profile JSON,只存
     * [ProxyCredentialVault](Keystore AES-GCM)。
     *
     * P2-3:EnvWriter.write 落盘的清单不再含凭据;凭据只在启动时由 ShellLauncher
     * 经 [EnvWriter.proxyCredentials] 取出、在内存里拼进运行时参数(aurora.envSwitches)。
     */
    fun proxyCredentials(envId: String): ProxyCredentials? {
        if (!AuroraEnvPaths.isValidEnvId(envId)) return null
        return runCatching { proxyVault.get(envId) }.getOrNull()
    }

    fun saveProxyCredentials(envId: String, credentials: ProxyCredentials?) {
        if (!AuroraEnvPaths.isValidEnvId(envId)) return
        runCatching { proxyVault.put(envId, credentials) }
    }

    fun delete(envId: String): Boolean {
        if (!AuroraEnvPaths.isValidEnvId(envId)) return false
        envWriter.delete(envId)
        return File(dir, "$envId.json").delete()
    }

    /** 供设置页显示占用(只统计环境 JSON,不含 Vault)。 */
    fun usageBytes(): Long =
        dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
}
