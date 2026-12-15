// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

enum class MirrorRegion {
    CN,
    TW_HK_MO,
    APAC,
    NORTH_AMERICA,
    EUROPE,
    UNKNOWN,
}

data class MirrorSource(
    val id: String,
    val label: String,
    val alpineBaseUrl: String,
    val termuxBaseUrl: String?,
)

object MirrorRegistry {
    private val tuna = MirrorSource(
        "tuna",
        "清华 TUNA",
        "https://mirrors.tuna.tsinghua.edu.cn/alpine/latest-stable/releases/aarch64/",
        "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main/",
    )
    private val aliyun = MirrorSource(
        "aliyun",
        "阿里云",
        "https://mirrors.aliyun.com/alpine/latest-stable/releases/aarch64/",
        null,
    )
    private val tencent = MirrorSource(
        "tencent",
        "腾讯云",
        "https://mirrors.cloud.tencent.com/alpine/latest-stable/releases/aarch64/",
        "https://mirrors.cloud.tencent.com/termux/apt/termux-main/",
    )
    private val huawei = MirrorSource(
        "huawei",
        "华为云",
        "https://mirrors.huaweicloud.com/alpine/latest-stable/releases/aarch64/",
        "https://mirrors.huaweicloud.com/termux/apt/termux-main/",
    )
    private val official = MirrorSource(
        "official",
        "官方源",
        "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64/",
        "https://packages.termux.dev/apt/termux-main/",
    )
    private val nanjing = MirrorSource(
        "nju",
        "南京大学",
        "https://mirror.nju.edu.cn/alpine/latest-stable/releases/aarch64/",
        null,
    )
    private val bfsu = MirrorSource(
        "bfsu",
        "北京外国语大学",
        "https://mirrors.bfsu.edu.cn/alpine/latest-stable/releases/aarch64/",
        null,
    )

    fun recommend(region: MirrorRegion): List<MirrorSource> = when (region) {
        MirrorRegion.CN -> listOf(tuna, aliyun, tencent, huawei, nanjing, bfsu, official)
        MirrorRegion.TW_HK_MO -> listOf(tuna, aliyun, tencent, official)
        MirrorRegion.APAC -> listOf(official, tuna, aliyun)
        MirrorRegion.NORTH_AMERICA -> listOf(official)
        MirrorRegion.EUROPE -> listOf(official)
        MirrorRegion.UNKNOWN -> listOf(tuna, aliyun, official)
    }

    val defaultOrder: List<MirrorSource>
        get() = listOf(tuna, aliyun, tencent, huawei, official)
}
