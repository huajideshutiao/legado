// SPDX-License-Identifier: GPL-3.0-only
// 来源：FongMi/TV cdc311120b03c310f8b475ae89108b6e178a052d catvod/src/main/java/com/github/catvod/runtime/PythonRuntime.java
package com.github.catvod.runtime;

import com.github.catvod.crawler.Spider;
import com.github.catvod.net.Net;

import java.util.function.Supplier;

public interface PythonRuntime extends RuntimePlugin {

    void initialize();

    default String format(String source) {
        throw new UnsupportedOperationException("Update the Python module to use YAPF formatting");
    }

    Spider spider(String api, String siteKey, Net.Cookies cookies, Supplier<String> userAgent);
}
