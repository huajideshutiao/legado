package androidx.core.os

import android.os.Handler
import android.os.Looper

/** JVM HandlerCompat link: delegates to the existing Handler, whose post dispatch is synchronous. */
object HandlerCompat {
    @JvmStatic
    fun createAsync(looper: Looper): Handler = Handler(looper)
}
