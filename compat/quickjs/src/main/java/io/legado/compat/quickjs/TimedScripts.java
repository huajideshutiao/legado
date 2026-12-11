// SPDX-License-Identifier: GPL-3.0-only
package io.legado.compat.quickjs;

import app.cash.quickjs.QuickJsException;
import androidx.annotation.Keep;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

@Keep
public final class TimedScripts {
    private static final String QUICKJS_CLASS = "app.cash.quickjs.QuickJs";
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private TimedScripts() {
    }

    public static String evaluate(String source, String optionsJson) {
        if (source == null) throw new IllegalArgumentException("Script source is required");
        try {
            Class.forName(QUICKJS_CLASS, true, TimedScripts.class.getClassLoader());
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("Pinned QuickJs class is unavailable", error);
        }
        byte[] sourceUtf8 = source.getBytes(StandardCharsets.UTF_8);
        byte[] optionsUtf8 = (optionsJson == null ? "{}" : optionsJson).getBytes(StandardCharsets.UTF_8);
        return nativeEvaluate(sourceUtf8, optionsUtf8, Thread.currentThread());
    }

    @Keep
    private static RuntimeException scriptException(String message, String jsStackTrace) {
        if (jsStackTrace != null && !jsStackTrace.isEmpty()) message += "\n" + jsStackTrace;
        return new QuickJsException(message, jsStackTrace);
    }

    @Keep
    private static String md5(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8));
            char[] result = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int octet = digest[i] & 0xff;
                result[i * 2] = HEX[octet >>> 4];
                result[i * 2 + 1] = HEX[octet & 0x0f];
            }
            return new String(result);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("MD5 is unavailable", error);
        }
    }

    @Keep
    private static native String nativeEvaluate(byte[] sourceUtf8, byte[] optionsUtf8, Thread thread);
}
