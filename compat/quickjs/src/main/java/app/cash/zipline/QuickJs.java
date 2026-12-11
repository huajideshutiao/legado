// SPDX-License-Identifier: Apache-2.0
package app.cash.zipline;

import java.io.Closeable;

/**
 * 本包自带的 QuickJS 绑定：Java 侧薄封装，原生符号由本包自编的 quickjs 库提供。
 *
 * <p>类名与 JNI 符号（{@code Java_app_cash_zipline_QuickJs_*}）保持一致：原生层沿用
 * cashapp/zipline 1.28.0 的实现（含 Windows 适配），但编译时排除了它用来移除 eval 的
 * 补丁，因此本绑定能执行源码字符串。不做桥接（CallChannel）能力。
 */
public final class QuickJs implements Closeable {
  private final long context;

  private QuickJs(long context) {
    this.context = context;
  }

  /** 创建解释器实例；每个实例都必须 {@link #close()} 释放原生内存。 */
  public static QuickJs create() {
    long context = createContext();
    if (context == 0) throw new OutOfMemoryError("Cannot create QuickJs instance");
    return new QuickJs(context);
  }

  /** 引擎版本号。 */
  public static String version() {
    return "2021-03-27";
  }

  /** 编译源码为字节码。 */
  public byte[] compile(String sourceCode, String fileName) {
    if (context == 0) throw new IllegalStateException("QuickJs instance was closed");
    return compile(context, sourceCode, fileName);
  }

  /** 执行字节码并返回结果。 */
  public Object execute(byte[] bytecode) {
    if (context == 0) throw new IllegalStateException("QuickJs instance was closed");
    return execute(context, bytecode);
  }

  /** 编译并执行源码，返回结果。 */
  public Object evaluate(String script, String fileName) {
    return execute(compile(script, fileName));
  }

  /** 设置内存上限（字节）。 */
  public void setMemoryLimit(long limit) {
    if (context == 0) throw new IllegalStateException("QuickJs instance was closed");
    setMemoryLimit(context, limit);
  }

  /** 设置 GC 阈值（字节）。 */
  public void setGcThreshold(long threshold) {
    if (context == 0) throw new IllegalStateException("QuickJs instance was closed");
    setGcThreshold(context, threshold);
  }

  /** 设置最大栈大小（字节）。 */
  public void setMaxStackSize(long size) {
    if (context == 0) throw new IllegalStateException("QuickJs instance was closed");
    setMaxStackSize(context, size);
  }

  /** 设置中断回调：引擎执行期间频繁轮询，返回 true 即中止。 */
  public void setInterruptHandler(InterruptHandler handler) {
    if (context == 0) throw new IllegalStateException("QuickJs instance was closed");
    setInterruptHandler(context, handler);
  }

  /** 触发一次垃圾回收。 */
  public void gc() {
    if (context == 0) throw new IllegalStateException("QuickJs instance was closed");
    gc(context);
  }

  @Override
  public void close() {
    long contextToClose = context;
    if (contextToClose == 0) return;
    destroyContext(contextToClose);
  }

  private static native long createContext();

  private static native void destroyContext(long context);

  private static native Object execute(long context, byte[] bytecode);

  private static native byte[] compile(long context, String sourceCode, String fileName);

  private static native void setInterruptHandler(long context, InterruptHandler handler);

  private static native void setMemoryLimit(long context, long limit);

  private static native void setGcThreshold(long context, long threshold);

  private static native void setMaxStackSize(long context, long size);

  private static native void gc(long context);

  static {
    QuickJsNativeLoader.load();
  }
}
