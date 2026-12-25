package com.aurora.console.export

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 导入主种子冲突/冲突策略判定的纯 JVM 单测。 */
class ImportRulesTest {

    private val envA = "env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W"
    private val envB = "env_01JQ8Z9K3M4N5P6Q7R8S9T0V2X"
    private val envC = "env_01JQ8Z9K3M4N5P6Q7R8S9T0V3Y"
    private val seed = ByteArray(32) { it.toByte() }
    private val otherSeed = ByteArray(32) { (it + 7).toByte() }

    @Test
    fun emptyMachineAdoptsIncomingSeed() {
        assertTrue(
            ImportRules.decideAdoptIncomingSeed(emptySet(), null, setOf(envA), seed, ImportConflictPolicy.SKIP),
        )
        // 本机只剩不可解的 vault 密文(localSeed=null)且没有环境,同样采用。
        assertTrue(
            ImportRules.decideAdoptIncomingSeed(emptySet(), null, setOf(envA), seed, ImportConflictPolicy.OVERWRITE),
        )
    }

    @Test
    fun sameSeedIsNotRewritten() {
        assertFalse(
            ImportRules.decideAdoptIncomingSeed(setOf(envA), seed.copyOf(), setOf(envA, envB), seed, ImportConflictPolicy.SKIP),
        )
        assertFalse(
            ImportRules.decideAdoptIncomingSeed(emptySet(), seed.copyOf(), setOf(envA), seed, ImportConflictPolicy.SKIP),
        )
    }

    @Test
    fun differentSeedRejectedUnlessOverwriteReplacesAllLocalEnvs() {
        // 本机有环境、主种子不同:SKIP 拒绝。
        assertThrows(ExportException::class.java) {
            ImportRules.decideAdoptIncomingSeed(setOf(envA), seed.copyOf(), setOf(envA), otherSeed, ImportConflictPolicy.SKIP)
        }
        // OVERWRITE 但包内没覆盖全部本机环境:仍拒绝(否则未被覆盖的本地环境会悄悄换种子)。
        assertThrows(ExportException::class.java) {
            ImportRules.decideAdoptIncomingSeed(setOf(envA, envB), seed.copyOf(), setOf(envA), otherSeed, ImportConflictPolicy.OVERWRITE)
        }
        // 本机种子不可解(localSeed=null)也按"不同种子"严格处理。
        assertThrows(ExportException::class.java) {
            ImportRules.decideAdoptIncomingSeed(setOf(envA), null, setOf(envA), otherSeed, ImportConflictPolicy.SKIP)
        }
        // OVERWRITE 且包内包含本机全部环境(可外加新环境):整体替换,采用包内种子。
        assertTrue(
            ImportRules.decideAdoptIncomingSeed(
                setOf(envA, envB),
                seed.copyOf(),
                setOf(envA, envB, envC),
                otherSeed,
                ImportConflictPolicy.OVERWRITE,
            ),
        )
    }

    @Test
    fun differentSeedOnEmptyMachineAdoptsEvenForSkip() {
        assertTrue(
            ImportRules.decideAdoptIncomingSeed(emptySet(), seed.copyOf(), setOf(envA), otherSeed, ImportConflictPolicy.SKIP),
        )
    }
}
