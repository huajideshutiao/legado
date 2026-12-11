// SPDX-License-Identifier: Apache-2.0
package app.cash.zipline;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 从包内加载自编的 quickjs 原生库。
 *
 * <p>宿主可用 {@code -Dlegado.compat.quickjs.library=<绝对路径>} 指定已解压的库；
 * 未指定时按当前平台的资源路径 {@code /jni/<arch>/quickjs.{dll,so,dylib}} 从类路径解出。
 */
final class QuickJsNativeLoader {
  private static final String LIBRARY_PROPERTY = "legado.compat.quickjs.library";
  private static final String LIBRARY_NAME_PROPERTY = "legado.compat.quickjs.library.name";

  private QuickJsNativeLoader() {
  }

  static void load() {
    String explicitPath = System.getProperty(LIBRARY_PROPERTY);
    if (explicitPath != null && !explicitPath.isEmpty()) {
      File library = new File(explicitPath);
      if (!library.isAbsolute() || !library.isFile()) {
        throw new IllegalStateException(
            "QuickJS native library path must be an existing absolute file: " + explicitPath);
      }
      System.load(library.getAbsolutePath());
      return;
    }

    String resource = "/jni/" + archName() + "/" + libraryFileName();
    try (InputStream input = QuickJs.class.getResourceAsStream(resource)) {
      if (input == null) {
        // 旧式宿主把库放在 {@code lib/<abi>/libquickjs.so} 并由类加载器提供;
        // 名称可通过属性覆盖（默认 quickjs）
        String name = System.getProperty(LIBRARY_NAME_PROPERTY, "quickjs");
        System.loadLibrary(name);
        return;
      }
      Path extracted = Files.createTempFile("quickjs", null);
      Files.copy(input, extracted, StandardCopyOption.REPLACE_EXISTING);
      extracted.toFile().deleteOnExit();
      System.load(extracted.toAbsolutePath().toString());
    } catch (IOException error) {
      throw new RuntimeException("Unable to extract QuickJS native library", error);
    }
  }

  private static String archName() {
    String arch = System.getProperty("os.arch", "").toLowerCase();
    if (arch.contains("aarch64") || arch.contains("arm64")) return "aarch64";
    if (arch.contains("amd64") || arch.contains("x86_64") || arch.contains("x64")) return "amd64";
    return arch;
  }

  private static String libraryFileName() {
    String os = System.getProperty("os.name", "").toLowerCase();
    if (os.contains("windows")) return "quickjs.dll";
    if (os.contains("mac") || os.contains("darwin")) return "libquickjs.dylib";
    return "libquickjs.so";
  }
}
