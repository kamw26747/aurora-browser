package com.aurora.console.export

import android.content.Context
import com.aurora.console.data.ProfileStore
import com.aurora.console.vault.MasterSeedVault
import com.aurora.console.vault.ProxyCredentials
import java.time.Instant

/**
 * Console 侧导出/导入编排:
 *  - 导出:选中的环境 JSON + 代理凭据 + 主种子 → [ExportPayload] → 口令加密([ExportPackage]);
 *  - 导入:口令解密 → 校验 schema/一致性/版本 → 用本机 Keystore 重新包裹主种子与代理凭据
 *    ([MasterSeedVault.putMasterSeed] / [ProfileStore.saveProxyCredentials]) → 经 [ProfileStore.save]
 *    重写环境 JSON 与 switches(种子由本机主种子 + envId 重新派生)。
 *
 * 主种子冲突规则(v1 单一主种子,无法在同机并存两个主种子):
 *  - 本机没有环境:直接采用包内主种子(覆盖本机残留 vault 密文);
 *  - 本机已有环境且主种子相同:正常按冲突策略导入;
 *  - 本机已有环境且主种子不同:仅当策略=OVERWRITE 且本机所有环境都在包内(整体替换)时
 *    才采用包内主种子;否则拒绝,避免未覆盖的本地环境指纹种子被悄悄改掉。
 */
class ExportManager(context: Context) {

    private val store = ProfileStore(context)
    private val masterVault = MasterSeedVault(context)

    /**
     * 导出指定环境为加密包字节。调用方负责写文件(SAF / 调试路径)。
     * 选中列表为空、含未知/重复 envId、口令为空时抛 [ExportException]。
     */
    fun exportPackage(selectedEnvIds: List<String>, password: CharArray): ByteArray {
        if (selectedEnvIds.isEmpty()) throw ExportException("请先选择至少一个环境")
        if (password.isEmpty()) throw ExportException("口令不能为空")
        if (selectedEnvIds.size != selectedEnvIds.toSet().size) throw ExportException("选择的环境有重复")
        val byId = store.list().associateBy { it.envId }
        val selected = selectedEnvIds.map { id ->
            byId[id] ?: throw ExportException("环境不存在: ${com.aurora.console.env.AuroraEnvPaths.sanitizeForMessage(id)}")
        }
        val masterSeed = masterVault.getOrCreateMasterSeed()
        try {
            val creds = selected.mapNotNull { profile ->
                store.proxyCredentials(profile.envId)?.let {
                    ExportProxyCredential(profile.envId, it.username, it.password)
                }
            }
            val payload = ExportPayload(
                exportedAt = Instant.now().toString(),
                profiles = selected,
                masterSeed = masterSeed.copyOf(),
                proxyCreds = creds,
            )
            val json = payload.toJsonText().toByteArray(Charsets.UTF_8)
            try {
                return ExportPackage.seal(json, password)
            } finally {
                json.fill(0)
            }
        } finally {
            masterSeed.fill(0)
        }
    }

    /** 解密、校验并导入加密包;失败抛 [ExportException],不留下半导入状态(校验全部在写入前)。 */
    fun importPackage(
        packageBytes: ByteArray,
        password: CharArray,
        policy: ImportConflictPolicy = ImportConflictPolicy.SKIP,
    ): ImportSummary {
        val plaintext = ExportPackage.open(packageBytes, password)
        try {
            val payload = ExportPayload.fromJsonText(String(plaintext, Charsets.UTF_8))
            return applyImport(payload, policy)
        } finally {
            plaintext.fill(0)
        }
    }

    private fun applyImport(payload: ExportPayload, policy: ImportConflictPolicy): ImportSummary {
        val local = store.list()
        val localIds = local.map { it.envId }.toSet()
        val incomingIds = payload.profiles.map { it.envId }.toSet()
        val decides = ImportRules.decideAdoptIncomingSeed(
            localEnvIds = localIds,
            localSeed = masterVault.getMasterSeedOrNull(),
            incomingEnvIds = incomingIds,
            incomingSeed = payload.masterSeed,
            policy = policy,
        )
        if (decides) {
            // 用本机 Android Keystore 重新包裹包内主种子(落盘 vault/master_seed.bin)。
            masterVault.putMasterSeed(payload.masterSeed)
        }

        val credsById = payload.proxyCreds.associateBy { it.envId }
        var imported = 0
        var overwritten = 0
        var skipped = 0
        for (profile in payload.profiles) {
            val exists = profile.envId in localIds
            if (exists && policy == ImportConflictPolicy.SKIP) {
                skipped++
                continue
            }
            val cred = credsById[profile.envId]
            // 包内无凭据的已覆盖环境要清掉本机旧凭据,保持与导出源一致;新环境无旧凭据时 put(envId, null) 为无操作。
            store.saveProxyCredentials(
                profile.envId,
                cred?.let { ProxyCredentials(it.username, it.password) },
            )
            store.save(profile)
            if (exists) overwritten++ else imported++
        }
        return ImportSummary(
            imported = imported,
            overwritten = overwritten,
            skipped = skipped,
            applied = imported + overwritten,
            total = payload.profiles.size,
        )
    }
}
