package io.legado.app.help.update

import io.legado.app.help.versionNameToVersionCode

/**
 * 版本号比较。
 *
 * legado 的版本号是 `3.<yy>.<MMDDHH>`, CI 测试构建是分钟码 `3.<yy>.<MMDDHHmm>`,
 * 第三段是零填充日期码。两个精度不同的版本号不能按数值直接比
 * (`3.26.11301742` 的数值大于 `3.26.120121`, 后者其实更新), 故沿用
 * [versionNameToVersionCode] 的定宽位槽编码 (日期码右补零到 8 位) 比较先后;
 * 编码相同再按 semver 规则比预发布后缀。
 */
object AppVersions {

    /** [candidate] 是否比 [current] 新。 */
    fun isNewer(candidate: String, current: String): Boolean = compare(candidate, current) > 0

    fun compare(a: String, b: String): Int {
        val (coreA, preA) = split(a)
        val (coreB, preB) = split(b)
        // 非纯数字段 (自定义 tag) 退回字符串比较
        if (!isNumericVersion(coreA) || !isNumericVersion(coreB)) return a.compareTo(b)
        val cmp = versionNameToVersionCode(coreA).compareTo(versionNameToVersionCode(coreB))
        return if (cmp != 0) cmp else comparePreRelease(preA, preB)
    }

    private fun isNumericVersion(version: String): Boolean =
        version.split('.').all { it.toLongOrNull() != null }

    /** 去 v/V 前缀与 build metadata, 拆成 (核心版本, 预发布标识)。 */
    private fun split(version: String): Pair<String, String> {
        val normalized = version.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        val core = normalized.substringBefore('-')
        val pre = normalized.substringAfter('-', "")
        return core to pre
    }

    /** semver 规则: 无预发布 > 有预发布; 数字标识按数值比且低于字母标识; 标识多者胜。 */
    private fun comparePreRelease(a: String, b: String): Int {
        if (a.isEmpty() && b.isEmpty()) return 0
        if (a.isEmpty()) return 1
        if (b.isEmpty()) return -1
        val idsA = a.split('.')
        val idsB = b.split('.')
        for (i in 0 until maxOf(idsA.size, idsB.size)) {
            val x = idsA.getOrNull(i) ?: return -1
            val y = idsB.getOrNull(i) ?: return 1
            val nx = x.toLongOrNull()
            val ny = y.toLongOrNull()
            val cmp = when {
                nx != null && ny != null -> nx.compareTo(ny)
                nx != null -> -1
                ny != null -> 1
                else -> x.compareTo(y)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }
}
