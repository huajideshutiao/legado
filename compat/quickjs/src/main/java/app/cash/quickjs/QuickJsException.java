// SPDX-License-Identifier: Apache-2.0
package app.cash.quickjs;

import androidx.annotation.Keep;

/**
 * 兼容包对外的异常类型：沿用旧绑定的包名与构造器签名，内部对齐官方绑定的语义。
 *
 * <p>旧绑定的 {@code app.cash.quickjs.QuickJs} 只支持 Linux/macOS，Windows 下无法编译其
 * JNI 层；本包改用官方的 {@code app.cash.zipline} 绑定并保留本类名，使消费方按
 * {@code app.cash.quickjs.} 前缀加载的契约不变。
 */
@Keep
public final class QuickJsException extends RuntimeException {
    private final String jsStackTrace;

    public QuickJsException(String message) {
        super(message);
        this.jsStackTrace = null;
    }

    public QuickJsException(String message, String jsStackTrace) {
        super(message);
        this.jsStackTrace = jsStackTrace;
    }

    public String getJsStackTrace() {
        return jsStackTrace;
    }
}
