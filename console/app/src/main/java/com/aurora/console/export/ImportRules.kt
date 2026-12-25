package com.aurora.console.export

/** 导入时已有 envId 的冲突策略(按计划 v1 提供两种;「新 id」留待后续)。 */
enum class ImportConflictPolicy {
    /** 跳过已有环境:本机 JSON、switches、代理凭据全部原样保留。 */
    SKIP,
    /** 覆盖已有环境:用包内配置替换,并重新写 switches/凭据;非包内环境不动。 */
    OVERWRITE,
}

/** 导入结果摘要(不含任何凭据/种子)。 */
data class ImportSummary(
    val imported: Int,
    val overwritten: Int,
    val skipped: Int,
    val applied: Int,
    val total: Int,
)

/**
 * 导入规则中可纯 JVM 测试的判定(不碰文件/Keystore)。
 *
 * 主种子冲突(v1 单一主种子,同机不能并存两个主种子):
 *  - 主种子相同:不替换本机主种子,按冲突策略照常导入;
 *  - 主种子不同且本机没有环境:采用包内主种子;
 *  - 主种子不同且本机已有环境:仅当策略=OVERWRITE 且本机所有 envId 都在包内
 *    (整体替换)时才采用包内主种子;否则拒绝,避免未被覆盖的本地环境指纹种子被悄悄改掉。
 */
object ImportRules {
    private const val SEED_CONFLICT_MESSAGE =
        "主种子不一致:本机已有其他环境,v1 不支持合并不同主种子的环境" +
            "(可先清空本机环境,或用「覆盖已有环境」且包内包含本机全部环境)"

    /** 返回 true 表示应采用(重新 Keystore 包裹并写入)包内主种子;false 表示沿用本机主种子。 */
    fun decideAdoptIncomingSeed(
        localEnvIds: Set<String>,
        localSeed: ByteArray?,
        incomingEnvIds: Set<String>,
        incomingSeed: ByteArray,
        policy: ImportConflictPolicy,
    ): Boolean {
        val sameSeed = localSeed != null && localSeed.contentEquals(incomingSeed)
        if (sameSeed) return false
        val replacesAllLocal = policy == ImportConflictPolicy.OVERWRITE && localEnvIds.all { it in incomingEnvIds }
        if (localEnvIds.isNotEmpty() && !replacesAllLocal) throw ExportException(SEED_CONFLICT_MESSAGE)
        return true
    }
}
