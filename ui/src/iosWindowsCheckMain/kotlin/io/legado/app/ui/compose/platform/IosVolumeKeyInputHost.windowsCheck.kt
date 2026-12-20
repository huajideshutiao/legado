package io.legado.app.ui.compose.platform

import androidx.compose.runtime.Composable

/**
 * Windows klib 校验专用 stub (源根 src/iosWindowsCheckMain, 仅非 mac 主机的
 * iosArm64Main/iosSimulatorArm64Main 编译挂载): 真实实现在 iosMain 的
 * IosVolumeKeyInputHost.kt, 依赖 volumebuttons cinterop (需本机 Apple SDK); iOS 17.2+ 的
 * 输出音量 KVO 与音频会话已收口到 :data 的 IosAudioSessionCoordinator。Windows 上由本 stub 顶替,
 * 使 MainViewController 的调用通过 klib 签名校验。
 *
 * 设备上编译真实实现 (mac), 本文件不挂载。
 */
@Composable
internal fun IosVolumeKeyInputHost() = Unit
