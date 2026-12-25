package com.aurora.console.env

import android.content.Context
import com.aurora.console.model.FingerprintProfile
import com.aurora.console.seed.EnvSeed
import com.aurora.console.vault.MasterSeedVault
import com.aurora.console.vault.ProxyCredentialVault
import java.io.File
import java.io.IOException

/**
 * 把环境清单落到磁盘:派生环境种子 → 渲染开关 → 原子写
 * `<filesDir>/AuroraEnvs/<envId>/aurora-env.switches`(目录 0700、文件 0600)。
 *
 * 原子写:先写 `aurora-env.switches.tmp` 再 rename,避免内核 0003/0004b 读到半截文件
 * (内核按 (路径, mtime) 缓存解析结果,半截文件会被当成最新版本缓存)。
 */
class EnvWriter(
    context: Context,
    private val vault: MasterSeedVault = MasterSeedVault(context),
    private val proxyVault: ProxyCredentialVault = ProxyCredentialVault(context),
) {
    private val filesDir: File = context.filesDir

    /** 写清单并返回文件句柄。 */
    @Synchronized
    fun write(profile: FingerprintProfile): File {
        val master = vault.getOrCreateMasterSeed()
        val seedHex = EnvSeed.envSeedHex(master, profile.envId)
        // 0038:代理凭据(账号密码)单独存在 Keystore 加密的 ProxyCredentialVault,
        // 渲染时以 user:pass@ 形式写进代理开关;没有凭据时与 0020 完全一致。
        val proxyCredentials = runCatching { proxyVault.get(profile.envId) }.getOrNull()
        val content = EnvSwitches.render(profile, seedHex, proxyCredentials)
        val dir = AuroraEnvPaths.envDir(filesDir, profile.envId)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建环境目录: ${dir.absolutePath}")
        restrictDir(dir)
        val target = File(dir, AuroraEnvPaths.SWITCHES_FILE)
        val tmp = File(dir, AuroraEnvPaths.SWITCHES_FILE + ".tmp")
        tmp.writeText(content, Charsets.UTF_8)
        restrictFile(tmp)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) throw IOException("无法替换清单文件: ${target.absolutePath}")
        }
        return target
    }

    /** 读取当前清单内容(不存在或 envId 非法返回 null;给诊断/设置页展示用)。 */
    fun read(envId: String): String? {
        if (!AuroraEnvPaths.isValidEnvId(envId)) return null
        val f = AuroraEnvPaths.switchesFile(filesDir, envId)
        return if (f.isFile) f.readText(Charsets.UTF_8) else null
    }

    /** 删除环境目录(只删该 envId 的目录,不做递归通配;envId 非法时什么都不做)。 */
    @Synchronized
    fun delete(envId: String) {
        if (!AuroraEnvPaths.isValidEnvId(envId)) return
        runCatching { proxyVault.delete(envId) }
        val dir = AuroraEnvPaths.envDir(filesDir, envId)
        if (dir.isDirectory) dir.deleteRecursively()
    }

    private fun restrictDir(dir: File) {
        dir.setReadable(false, false)
        dir.setWritable(false, false)
        dir.setExecutable(false, false)
        dir.setReadable(true, true)
        dir.setWritable(true, true)
        dir.setExecutable(true, true)
    }

    private fun restrictFile(f: File) {
        f.setReadable(false, false)
        f.setWritable(false, false)
        f.setExecutable(false, false)
        f.setReadable(true, true)
        f.setWritable(true, true)
    }
}
