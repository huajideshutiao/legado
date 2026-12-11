// JVM Uri implementation for CatVod extension APIs. Uses java.net.URI for parsing and Android-compatible percent encoding for builder operations.
package android.net

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

class Uri private constructor(private val raw: String) {

    private val parsed: URI? = runCatching { URI(raw) }.getOrNull()

    fun getPath(): String? = parsed?.path

    fun getHost(): String? = parsed?.host

    fun getScheme(): String? = parsed?.scheme

    fun getQuery(): String? = parsed?.query

    fun getLastPathSegment(): String? = parsed?.rawPath
        ?.trimEnd('/')
        ?.substringAfterLast('/')
        ?.takeIf { it.isNotEmpty() }
        ?.let { decode(it) }

    fun getQueryParameter(key: String?): String? {
        if (key.isNullOrEmpty()) return null
        return parsed?.rawQuery
            ?.split('&')
            ?.firstOrNull { it.substringBefore('=') == key }
            ?.substringAfter('=', "")
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
    }

    fun buildUpon(): Builder = Builder().also { builder ->
        val uri = parsed
        if (uri == null) {
            builder.encodedPath(raw)
        } else {
            builder.scheme(uri.scheme)
                .encodedAuthority(uri.rawAuthority)
                .encodedPath(uri.rawPath)
                .encodedQuery(uri.rawQuery)
                .encodedFragment(uri.rawFragment)
        }
    }

    override fun toString(): String = raw

    class Builder {
        private var schemeValue: String? = null
        private var authorityValue: String? = null
        private var hasAuthority = false
        private var pathValue: String? = null
        private var queryValue: String? = null
        private var fragmentValue: String? = null

        fun scheme(scheme: String?): Builder = apply {
            schemeValue = scheme?.replace("://", "")
        }

        fun authority(authority: String?): Builder = apply {
            hasAuthority = authority != null
            authorityValue = authority?.let { encode(it) }
        }

        fun encodedAuthority(authority: String?): Builder = apply {
            hasAuthority = authority != null
            authorityValue = authority
        }

        fun path(path: String?): Builder = apply {
            pathValue = path?.let { encode(it, "/") }
        }

        fun encodedPath(path: String?): Builder = apply {
            pathValue = path
        }

        fun appendPath(segment: String): Builder = appendEncodedPath(encode(segment)!!)

        fun appendEncodedPath(segment: String): Builder = apply {
            val old = pathValue.orEmpty()
            pathValue = when {
                old.isEmpty() -> "/$segment"
                old.endsWith('/') -> old + segment
                else -> "$old/$segment"
            }
        }

        fun query(query: String?): Builder = apply {
            queryValue = query?.let { encode(it) }
        }

        fun encodedQuery(query: String?): Builder = apply {
            queryValue = query
        }

        fun appendQueryParameter(key: String?, value: String?): Builder = apply {
            val parameter = "${encode(key)}=${encode(value)}"
            queryValue = when {
                queryValue.isNullOrEmpty() -> parameter
                else -> "${queryValue}&$parameter"
            }
        }

        fun clearQuery(): Builder = apply { queryValue = null }

        fun fragment(fragment: String?): Builder = apply {
            fragmentValue = fragment?.let { encode(it) }
        }

        fun encodedFragment(fragment: String?): Builder = apply {
            fragmentValue = fragment
        }

        fun clearFragment(): Builder = apply { fragmentValue = null }

        fun build(): Uri {
            val value = buildString {
                schemeValue?.let { append(it).append(':') }
                if (hasAuthority) append("//").append(authorityValue.orEmpty())
                val path = pathValue.orEmpty()
                if ((schemeValue != null || hasAuthority) && path.isNotEmpty() && !path.startsWith('/')) {
                    append('/')
                }
                append(path)
                queryValue?.let { append('?').append(it) }
                fragmentValue?.let { append('#').append(it) }
            }
            return Uri(value)
        }

        override fun toString(): String = build().toString()
    }

    companion object {
        private const val HEX = "0123456789ABCDEF"

        @JvmStatic
        fun parse(s: String?): Uri = Uri(s.orEmpty())

        @JvmStatic
        fun fromFile(file: File): Uri {
            val path = file.absolutePath.replace('\\', '/')
            val absolutePath = if (path.matches(Regex("^[A-Za-z]:/.*"))) "/$path" else path
            return Uri("file://${encode(absolutePath, "/:")}")
        }

        @JvmStatic
        fun decode(s: String?): String? {
            if (s == null) return null
            val result = StringBuilder(s.length)
            val bytes = ByteArrayOutputStream(s.length)
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .replaceWith("\uFFFD")
                .onUnmappableCharacter(CodingErrorAction.REPORT)

            fun flushBytes() {
                if (bytes.size() == 0) return
                result.append(decoder.decode(ByteBuffer.wrap(bytes.toByteArray())))
                bytes.reset()
            }

            var index = 0
            while (index < s.length) {
                var char = s[index++]
                when (char) {
                    '+' -> {
                        flushBytes()
                        result.append('+')
                    }
                    '%' -> {
                        var value = 0
                        var digitsRemaining = 2
                        while (digitsRemaining > 0) {
                            if (index >= s.length) {
                                flushBytes()
                                result.append('\uFFFD')
                                return result.toString()
                            }
                            char = s[index++]
                            val digit = when (char) {
                                in '0'..'9' -> char - '0'
                                in 'a'..'f' -> char - 'a' + 10
                                in 'A'..'F' -> char - 'A' + 10
                                else -> -1
                            }
                            if (digit < 0) {
                                flushBytes()
                                result.append('\uFFFD')
                                break
                            }
                            value = value * 16 + digit
                            digitsRemaining--
                        }
                        bytes.write(value)
                    }
                    else -> {
                        flushBytes()
                        result.append(char)
                    }
                }
            }
            flushBytes()
            return result.toString()
        }

        @JvmStatic
        fun encode(s: String?): String? = encode(s, null)

        @JvmStatic
        fun encode(s: String?, allow: String?): String? {
            if (s == null) return null
            val allowed = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-!.~'()*" + allow.orEmpty()
            val result = StringBuilder(s.length)
            for (byte in s.toByteArray(StandardCharsets.UTF_8)) {
                val value = byte.toInt() and 0xFF
                if (value < 128 && allowed.indexOf(value.toChar()) >= 0) {
                    result.append(value.toChar())
                } else {
                    result.append('%').append(HEX[value ushr 4]).append(HEX[value and 0x0F])
                }
            }
            return result.toString()
        }
    }
}
