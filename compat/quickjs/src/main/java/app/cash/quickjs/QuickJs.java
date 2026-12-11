// SPDX-License-Identifier: Apache-2.0
package app.cash.quickjs;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.Closeable;

/**
 * 兼容包对外的 QuickJS 绑定入口：保留旧绑定的包名与方法签名，实现转发到官方绑定。
 *
 * <p>旧绑定（{@code zhanghai/quickjs-java}）的 JNI 层只按 Android/Linux/macOS 的
 * {@code jint == int} 编写，Windows（LLP64，{@code jint == long}）下无法编译；官方绑定
 * {@code app.cash.zipline:zipline-jvm} 自带 Windows/Linux/macOS 预编译库，故改由它承担引擎，
 * 本类只做等价转发，使消费方仍按 {@code app.cash.quickjs.} 前缀加载。
 */
@Keep
public final class QuickJs implements Closeable {
  private final app.cash.zipline.QuickJs delegate;

  private QuickJs(app.cash.zipline.QuickJs delegate) {
    this.delegate = delegate;
  }

  /**
   * 创建解释器实例；每个实例都必须调用 {@link #close()} 释放原生内存。
   */
  @NonNull
  public static QuickJs create() {
    return new QuickJs(app.cash.zipline.QuickJs.create());
  }

  /**
   * 执行脚本并返回结果，{@code fileName} 用于错误定位。
   *
   * @throws QuickJsException 脚本执行出错时
   */
  @Nullable
  public Object evaluate(@NonNull String script, @NonNull String fileName) {
    try {
      return delegate.evaluate(script, fileName);
    } catch (app.cash.zipline.QuickJsException error) {
      throw translate(error);
    }
  }

  /**
   * 执行脚本并返回结果。
   *
   * @throws QuickJsException 脚本执行出错时
   */
  @Nullable
  public Object evaluate(@NonNull String script) {
    return evaluate(script, "?");
  }

  /** 官方绑定抛自己的异常类型，这里转译成包对外的类型，保持旧 catch 契约 */
  @NonNull
  private static QuickJsException translate(@NonNull app.cash.zipline.QuickJsException error) {
    String message = error.getMessage();
    return new QuickJsException(message == null ? "QuickJS error" : message);
  }

  /**
   * 编译源码为字节码，{@code fileName} 用于错误定位。
   *
   * @throws QuickJsException 编译出错时
   */
  @NonNull
  public byte[] compile(@NonNull String sourceCode, @NonNull String fileName) {
    try {
      return delegate.compile(sourceCode, fileName);
    } catch (app.cash.zipline.QuickJsException error) {
      throw translate(error);
    }
  }

  /**
   * 执行字节码并返回结果。
   *
   * @throws QuickJsException 加载或执行出错时
   */
  @Nullable
  public Object execute(@NonNull byte[] bytecode) {
    try {
      return delegate.execute(bytecode);
    } catch (app.cash.zipline.QuickJsException error) {
      throw translate(error);
    }
  }

  /**
   * 把 Java 对象暴露为 JS 全局对象。
   *
   * @throws UnsupportedOperationException 官方绑定没有等价的代理式绑定，需改用 Zipline 桥
   */
  public <T> void set(@NonNull String name, @NonNull Class<T> type, @NonNull T object) {
    throw new UnsupportedOperationException(
        "app.cash.zipline 绑定不提供代理式 set()；请改用 Zipline bridge 或 evaluate() 注入");
  }

  /**
   * 取回 JS 全局对象。
   *
   * @throws UnsupportedOperationException 官方绑定没有等价的代理式绑定，需改用 Zipline 桥
   */
  public <T> T get(@NonNull String name, @NonNull Class<T> type) {
    throw new UnsupportedOperationException(
        "app.cash.zipline 绑定不提供代理式 get()；请改用 Zipline bridge 或 evaluate() 读取");
  }

  /**
   * 安装中断回调：引擎在脚本执行期间频繁轮询，返回 true 即中止执行。
   */
  public void setInterruptHandler(@Nullable app.cash.zipline.InterruptHandler handler) {
    delegate.setInterruptHandler(handler);
  }

  /**
   * 触发一次垃圾回收。
   */
  public void gc() {
    delegate.gc();
  }

  @Override
  public void close() {
    delegate.close();
  }
}
