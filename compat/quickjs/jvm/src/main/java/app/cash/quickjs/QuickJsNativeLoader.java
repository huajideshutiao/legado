/*
 * Copyright (C) 2021 Square, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package app.cash.quickjs;

import java.io.File;

/**
 * Loads the optional compatibility runtime's native library selected by its host manager.
 *
 * Modified from upstream: the host manager supplies the extracted native-library path.
 */
final class QuickJsNativeLoader {
  private static final String LIBRARY_PROPERTY = "legado.compat.quickjs.library";

  static void load() {
    String libraryPath = System.getProperty(LIBRARY_PROPERTY);
    if (libraryPath == null || libraryPath.isEmpty()) {
      throw new IllegalStateException("Set -D" + LIBRARY_PROPERTY + " to the extracted QuickJS native library before loading QuickJs");
    }
    File library = new File(libraryPath);
    if (!library.isAbsolute() || !library.isFile()) {
      throw new IllegalStateException("QuickJS native library path must be an existing absolute file: " + libraryPath);
    }
    System.load(library.getAbsolutePath());
  }
}
