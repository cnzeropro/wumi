package org.zero.wumi

import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * 明文端点扫描（架构级回归，纯 JVM）：main 源码不得出现 `http://` 字符串字面量——
 * 本应用只与 HTTPS 端点通信（WebDAV 同步、汇率拉取），明文端点即传输泄露面；
 * 编译期无人拦截此类字符串，靠扫源码兜底。
 *
 * Gradle 单测工作目录随配置不同（AGP 默认=模块目录，部分配置=仓库根），
 * 路径解析双候选兜底；都不可达时按 Assume 跳过而非误报。
 */
class PlaintextScanTest {

    @Test
    fun no_cleartext_urls_in_main_sources() {
        val root = listOf(Paths.get("app/src/main/java"), Paths.get("src/main/java"))
            .firstOrNull(Files::isDirectory)
        Assume.assumeTrue("sources not reachable from test working dir", root != null)
        val files = Files.walk(root).use { stream ->
            stream.filter { it.toString().endsWith(".kt") }.toList()
        }
        // 假绿守护：路径存在却扫不到任何 .kt 说明可达性判断有漏洞，按失败暴露而非静默通过
        assertTrue("scan covered no kotlin sources under $root", files.isNotEmpty())
        val regex = Regex("\"http://[^\"]*\"")
        val hits = files.flatMap { path -> regex.findAll(String(Files.readAllBytes(path), Charsets.UTF_8)).toList() }
        assertTrue("发现明文 http 字面量：$hits", hits.isEmpty())
    }
}
