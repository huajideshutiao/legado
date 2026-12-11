// SPDX-License-Identifier: Apache-2.0
package app.cash.zipline;

/**
 * 原生绑定抛出的脚本异常（保留官方包名，与原生层的异常构造调用一致）。
 */
public class QuickJsException extends RuntimeException {
  private final String jsStackTrace;

  public QuickJsException(String message) {
    this(message, null);
  }

  public QuickJsException(String message, String jsStackTrace) {
    super(message);
    this.jsStackTrace = jsStackTrace;
  }

  public String getJsStackTrace() {
    return jsStackTrace;
  }
}
