package io.legado.app.ui.book.audio

import android.os.Build
import android.view.WindowManager

/** 悬浮窗窗口类型: 26 以下没有 TYPE_APPLICATION_OVERLAY, 用 TYPE_PHONE。 */
fun overlayWindowType(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }
