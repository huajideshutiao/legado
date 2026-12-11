// SPDX-License-Identifier: GPL-3.0-only
package io.legado.compat.quickjs;

import androidx.annotation.Keep;

import app.cash.quickjs.QuickJs;
import app.cash.quickjs.QuickJsException;

/**
 * 兼容包对外的脚本入口：在 QuickJS 里执行源码并返回 JSON 结果。
 *
 * <p>选项解析与全局注入在 JS 侧完成；超时通过引擎的中断回调实现（执行期间被频繁轮询，
 * 到点即中止）。旧实现把超时与 md5 回调放在自编的 JNI 层，那套绑定在 Windows 下无法编译，
 * 现改为纯 Java + 自带引擎。
 */
@Keep
public final class TimedScripts {
    /** 选项解析与全局注入；返回超时值（毫秒）。 */
    private static final String PRELUDE = String.join("\n",
        "((optionsText) => {",
        "  const has = Object.prototype.hasOwnProperty;",
        "  const options = JSON.parse(optionsText);",
        "  if (options === null || typeof options !== 'object' || Array.isArray(options))",
        "    throw new TypeError('Invalid script options');",
        "  const timeout = has.call(options, 'timeout') ? options.timeout : 5000;",
        "  if (typeof timeout !== 'number' || !Number.isSafeInteger(timeout) ||",
        "      timeout < 1 || timeout > 9007199254740991)",
        "    throw new TypeError('Invalid script timeout');",
        "  const globals = has.call(options, 'globals') ? options.globals : {};",
        "  if (globals === null || typeof globals !== 'object' || Array.isArray(globals) ||",
        "      has.call(globals, 'md5X'))",
        "    throw new TypeError('Invalid script globals');",
        "  const define = Object.defineProperty;",
        "  define(globalThis, 'md5X', {value: globalThis.__md5x, writable: true, configurable: true});",
        "  for (const key of Object.keys(globals))",
        "    define(globalThis, key, {value: globals[key], writable: true, configurable: true});",
        "  return timeout;",
        "})"
    );

    /** 纯 JS 的 MD5（RFC 1321），供 md5X 使用，避免 Java↔JS 回调。 */
    private static final String MD5_SOURCE = String.join("\n",
        "((input) => {",
        "  const s = [7,12,17,22,7,12,17,22,7,12,17,22,7,12,17,22,",
        "             5,9,14,20,5,9,14,20,5,9,14,20,5,9,14,20,",
        "             4,11,16,23,4,11,16,23,4,11,16,23,4,11,16,23,",
        "             6,10,15,21,6,10,15,21,6,10,15,21,6,10,15,21];",
        "  const K = [];",
        "  for (let i = 0; i < 64; i++) K[i] = Math.floor(Math.abs(Math.sin(i + 1)) * 4294967296);",
        "  const bytes = [];",
        "  for (const ch of unescape(encodeURIComponent(input))) bytes.push(ch.charCodeAt(0) & 0xff);",
        "  let bitLen = bytes.length * 8;",
        "  bytes.push(0x80);",
        "  while (bytes.length % 64 !== 56) bytes.push(0);",
        "  for (let i = 0; i < 8; i++) {",
        "    bytes.push(Math.floor(bitLen / Math.pow(2, i * 8)) & 0xff);",
        "  }",
        "  let a0 = 0x67452301, b0 = 0xefcdab89, c0 = 0x98badcfe, d0 = 0x10325476;",
        "  const add = (x, y) => (x + y) | 0;",
        "  const rol = (x, n) => (x << n) | (x >>> (32 - n));",
        "  for (let off = 0; off < bytes.length; off += 64) {",
        "    const M = [];",
        "    for (let i = 0; i < 16; i++) {",
        "      M[i] = bytes[off + i * 4] | (bytes[off + i * 4 + 1] << 8) |",
        "             (bytes[off + i * 4 + 2] << 16) | (bytes[off + i * 4 + 3] << 24);",
        "    }",
        "    let A = a0, B = b0, C = c0, D = d0;",
        "    for (let i = 0; i < 64; i++) {",
        "      let F, g;",
        "      if (i < 16) { F = (B & C) | (~B & D); g = i; }",
        "      else if (i < 32) { F = (D & B) | (~D & C); g = (5 * i + 1) % 16; }",
        "      else if (i < 48) { F = B ^ C ^ D; g = (3 * i + 5) % 16; }",
        "      else { F = C ^ (B | ~D); g = (7 * i) % 16; }",
        "      F = add(add(add(F, A), K[i]), M[g]);",
        "      A = D; D = C; C = B;",
        "      B = add(B, rol(F, s[i]));",
        "    }",
        "    a0 = add(a0, A); b0 = add(b0, B); c0 = add(c0, C); d0 = add(d0, D);",
        "  }",
        "  const hex = (n) => {",
        "    let out = '';",
        "    for (let i = 0; i < 4; i++) {",
        "      const b = (n >>> (i * 8)) & 0xff;",
        "      out += (b < 16 ? '0' : '') + b.toString(16);",
        "    }",
        "    return out;",
        "  };",
        "  return hex(a0) + hex(b0) + hex(c0) + hex(d0);",
        "})"
    );

    private TimedScripts() {
    }

    /**
     * 执行 {@code source}，{@code optionsJson} 支持 {@code timeout}（毫秒，默认 5000）与
     * {@code globals}。
     *
     * @return 结果的 JSON 文本
     * @throws QuickJsException 脚本报错或超时
     */
    public static String evaluate(String source, String optionsJson) {
        if (source == null) throw new IllegalArgumentException("Script source is required");
        String options = optionsJson == null ? "{}" : optionsJson;
        try (QuickJs js = QuickJs.create()) {
            js.evaluate("globalThis.__md5x = " + MD5_SOURCE, "spider-md5.js");
            Object timeoutValue = js.evaluate(
                "(" + PRELUDE + ")(" + toJsString(options) + ")",
                "spider-options.js");
            long timeoutMs = timeoutValue instanceof Number ? ((Number) timeoutValue).longValue() : 5000L;
            long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
            Thread owner = Thread.currentThread();
            js.setInterruptHandler(new app.cash.zipline.InterruptHandler() {
                @Override
                public boolean poll() {
                    return System.nanoTime() >= deadline || owner.isInterrupted();
                }
            });
            Object result;
            try {
                result = js.evaluate(wrapSource(source), "spider-eval.js");
            } catch (QuickJsException error) {
                if (System.nanoTime() >= deadline) {
                    throw new QuickJsException("Script evaluation timed out after " + timeoutMs + " ms");
                }
                throw error;
            }
            if (!(result instanceof String)) {
                throw new QuickJsException("Script result must be JSON");
            }
            return (String) result;
        }
    }

    /**
     * 把源码包装成「执行 + 序列化」的单次求值，返回 JSON 文本。
     *
     * <p>native 层只回传标量，对象必须先在引擎内 stringify。表达式按 {@code return (src)}
     * 求值；含语句的脚本回退为函数体执行（无末值时报「必须是 JSON」，与旧实现一致）。
     */
    private static String wrapSource(String source) {
        // 表达式优先; 语句脚本把末段作为返回值拼在同一函数体内执行, 保留前文的 var/声明
        return "(() => {"
            + "const __src = " + toJsString(source) + ";"
            + "const __json = (__value) => JSON.stringify(__value, (k, v) => {"
            + "  if (v && typeof v.then === 'function') throw new TypeError('Script result must be JSON');"
            + "  return v;"
            + "});"
            + "let __value;"
            + "try { __value = Function('return (' + __src + ')')(); }"
            + "catch (__exprError) {"
            + "  const __cut = Math.max(__src.lastIndexOf(';'), __src.lastIndexOf('}'));"
            + "  const __head = __cut >= 0 ? __src.substring(0, __cut + 1) : '';"
            + "  const __last = __cut >= 0 ? __src.substring(__cut + 1).trim() : __src.trim();"
            + "  try {"
            + "    __value = __last ? Function(__head + ' return (' + __last + ');')() : Function(__src)();"
            + "  } catch (__stmtError) {"
            + "    __value = Function(__src)();"
            + "  }"
            + "}"
            + "const __text = __json(__value);"
            + "if (__text === undefined) throw new TypeError('Script result must be JSON');"
            + "return __text;"
            + "})()";
    }

    /** 以 JS 字符串字面量形式嵌入，避免引号/换行/非 ASCII 破坏脚本。 */
    private static String toJsString(String value) {
        StringBuilder out = new StringBuilder(value.length() + 16).append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                case '\u2028': out.append("\\u2028"); break;
                case '\u2029': out.append("\\u2029"); break;
                default:
                    if (ch < 0x20) {
                        out.append(String.format("\\u%04x", (int) ch));
                    } else {
                        out.append(ch);
                    }
            }
        }
        return out.append('"').toString();
    }
}
