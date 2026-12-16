package io.legado.app.ui.compose.platform

import androidx.compose.runtime.Composable

/**
 * 底部"强制系统手势区"高度（px，全窗坐标）。
 *
 * Android 取 `WindowInsets.mandatorySystemGestures` 的 bottom inset（API 30+，全面屏手势导航的
 * home 指示条那一条带子）；CMP 1.11.1 经 `getInsets(type)` 读取，随系统手势条当前可见性取值。
 * iOS 读系统真实 `WindowInsets.mandatorySystemGestures`（主窗口底部固定 13dp 只替换
 * navigationBars/systemBars，不影响此处手势禁区）；鸿蒙取 `navigationBars` bottom；桌面恒 0。
 *
 * 阅读页触摸分发器用它拦截落在该带子内的手势（对照原版 ReadView.onTouchEvent 开头的
 * mandatorySystemGestures 判据），避免翻页动画与系统返回/回主页手势打架。
 */
@Composable
expect fun rememberMandatoryGestureBottomPx(): Int
