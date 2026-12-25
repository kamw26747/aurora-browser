package com.aurora.console.export

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** 加密包文件读取工具:带上限流式读取,避免超大输入把导入流程 OOM。 */
object PackageIo {
    fun readCapped(input: InputStream, maxBytes: Int = ExportPackage.MAX_PACKAGE_BYTES): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw ExportException("加密包超过大小上限($maxBytes 字节)")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
