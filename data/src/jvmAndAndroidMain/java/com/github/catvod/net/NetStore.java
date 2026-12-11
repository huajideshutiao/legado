// SPDX-License-Identifier: GPL-3.0-only
// 来源：FongMi/TV cdc311120b03c310f8b475ae89108b6e178a052d catvod/src/main/java/com/github/catvod/net/NetStore.java
package com.github.catvod.net;

import com.github.catvod.Runtime;
import com.github.catvod.utils.Crypto;
import com.github.catvod.utils.Path;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;

final class NetStore {

    private static final long MAX_BYTES = 16 * 1024 * 1024;
    private static final Object LOCK = new Object();
    private final File directory;

    NetStore(String siteKey) {
        if (siteKey == null || siteKey.isEmpty()) throw new IllegalArgumentException("Cache requires a site key");
        directory = new File(Runtime.context().getCacheDir(), "spider/" + Crypto.sha256(siteKey));
    }

    String get(String key) {
        File file = file(key);
        synchronized (LOCK) {
            if (!file.isFile()) return null;
            try {
                return Path.readOrThrow(new FileInputStream(file));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    void set(String key, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        File file = file(key);
        synchronized (LOCK) {
            if (bytes.length > MAX_BYTES) {
                delete(file);
                return;
            }
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalStateException("Cannot create cache directory");
            try {
                Path.writeAtomically(file, bytes);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            prune();
        }
    }

    void remove(String key) {
        synchronized (LOCK) {
            if (key != null) {
                File file = file(key);
                delete(file);
            } else {
                File[] files = directory.listFiles();
                if (files != null) for (File file : files) delete(file);
            }
        }
    }

    private void prune() {
        File[] files = directory.listFiles();
        if (files == null) throw new IllegalStateException("Cannot read cache directory");
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        long bytes = 0;
        for (File file : files) bytes += file.length();
        for (int i = 0; i < files.length && (files.length - i > 64 || bytes > MAX_BYTES); i++) {
            bytes -= files[i].length();
            delete(files[i]);
        }
    }

    private File file(String key) {
        return new File(directory, Crypto.sha256(key));
    }

    private void delete(File file) {
        if (file.exists() && !file.delete()) throw new IllegalStateException("Cannot delete cache file");
    }
}
