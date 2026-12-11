package io.legado.desktop.help.tvbox

import com.github.catvod.net.Net
import com.github.catvod.net.NetOptions
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** Python 辅助层只引用宿主 Net，网络实现和 Cookie 策略均由 Net 持有。 */
class PythonStreams : AutoCloseable {
    private val lock = Any()
    private val scopes = HashSet<PythonStreamScope>()
    private val readers = HashSet<PythonStreamReader>()
    private val bodies = HashSet<PythonProxyInputStream>()
    private var closed = false

    fun open(net: Net, url: String, optionsJson: String, scope: PythonStreamScope?): PythonStreamReader {
        synchronized(lock) { check(!closed) { "Python stream owner closed" } }
        val pending = net.requestStreamAsync(url, NetOptions.from(optionsJson))
        scope?.track(pending)
        try {
            val response = pending.get()
            val reader = PythonStreamReader(response) {
                synchronized(lock) { readers.remove(it) }
                scope?.release(it)
            }
            synchronized(lock) {
                if (closed) {
                    reader.close()
                    throw IOException("Python stream owner closed")
                }
                readers.add(reader)
            }
            scope?.accept(reader)
            return reader
        } catch (error: InterruptedException) {
            pending.cancel(true)
            Thread.currentThread().interrupt()
            throw error
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } finally {
            scope?.release(pending)
        }
    }

    fun body(source: PythonProxyStream): InputStream {
        val scope = PythonStreamScope()
        val body = PythonProxyInputStream(source, scope) {
            synchronized(lock) {
                scopes.remove(scope)
                bodies.remove(it)
            }
        }
        val registered = synchronized(lock) {
            if (closed) false else {
                scopes.add(scope)
                bodies.add(body)
                true
            }
        }
        if (!registered) {
            val error = IllegalStateException("Python stream owner closed")
            try {
                body.close()
            } catch (closing: Throwable) {
                if (closing !== error) error.addSuppressed(closing)
            }
            throw error
        }
        return body
    }

    /** 先取消宿主 IO，才等待 Python finally/destroy 回调。 */
    fun cancel() {
        val active = synchronized(lock) {
            closed = true
            scopes.toList() to readers.toList()
        }
        closeAll(active.first + active.second)
    }

    /** 仅在 CPython 已退出后释放回调引用，此时无需调用已终止的 Python close。 */
    fun abandon() {
        val active = synchronized(lock) { bodies.toList() }
        active.forEach { it.abandon() }
    }

    override fun close() {
        var failure: Throwable? = null
        try {
            cancel()
        } catch (error: Throwable) {
            failure = error
        }
        val active = synchronized(lock) { bodies.toList() }
        try {
            closeAll(active)
        } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
        }
        if (failure != null) throw failure
    }
}

/** 显式作用域跨过 Py4J 双向线程边界，不依赖 JVM ThreadLocal。 */
class PythonStreamScope : AutoCloseable {
    private val lock = Any()
    private val pending = HashSet<CompletableFuture<*>>()
    private val readers = HashSet<PythonStreamReader>()
    private var closed = false

    internal fun track(request: CompletableFuture<*>) {
        synchronized(lock) {
            if (closed) request.cancel(true) else pending.add(request)
        }
    }

    internal fun release(request: CompletableFuture<*>) {
        synchronized(lock) { pending.remove(request) }
    }

    internal fun accept(reader: PythonStreamReader) {
        synchronized(lock) {
            if (!closed) {
                readers.add(reader)
                return
            }
        }
        reader.close()
        throw IOException("Python proxy stream closed")
    }

    internal fun release(reader: PythonStreamReader) {
        synchronized(lock) { readers.remove(reader) }
    }

    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            pending.forEach { it.cancel(true) }
            pending.clear()
            readers.toList().also { readers.clear() }
        }
        closeAll(active)
    }
}

class PythonStreamReader internal constructor(
    private val stream: Net.StreamResult,
    private val onClose: (PythonStreamReader) -> Unit,
) : InputStream() {
    private val closed = AtomicBoolean()
    private val reading = AtomicBoolean()
    @Volatile private var eof = false

    fun metadata(): String = JSONObject()
        .put("code", stream.code)
        .put("headers", JSONObject(stream.headers))
        .put("contentType", stream.contentType)
        .toString()

    fun readChunk(size: Int): ByteArray? {
        require(size in 1..1_048_576) { "Chunk size must be 1..1048576 bytes" }
        val buffer = ByteArray(size)
        val count = read(buffer)
        return if (count < 0) null else buffer.copyOf(count)
    }

    override fun read(): Int {
        val buffer = ByteArray(1)
        return if (read(buffer) < 0) -1 else buffer[0].toInt() and 255
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        checkRange(buffer, offset, length)
        if (length == 0) return 0
        if (eof) return -1
        if (closed.get()) throw IOException("Python stream reader closed")
        if (!reading.compareAndSet(false, true)) throw IOException("Python stream read already pending")
        try {
            val count = stream.read(buffer, offset, length)
            if (count < 0) {
                eof = true
                close()
            }
            return count
        } catch (error: Throwable) {
            try {
                close()
            } catch (closing: Throwable) {
                if (error !== closing) error.addSuppressed(closing)
            }
            throw error
        } finally {
            reading.set(false)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            stream.close()
        } finally {
            onClose(this)
        }
    }
}

private class PythonProxyInputStream(
    private val source: PythonProxyStream,
    private val scope: PythonStreamScope,
    private val onClose: (PythonProxyInputStream) -> Unit,
) : InputStream() {
    private val readLock = Any()
    private val closed = AtomicBoolean()
    private val reading = AtomicBoolean()
    private val released = AtomicBoolean()
    private var chunk = ByteArray(0)
    private var position = 0

    override fun read(): Int {
        val buffer = ByteArray(1)
        return if (read(buffer) < 0) -1 else buffer[0].toInt() and 255
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        checkRange(target, offset, length)
        if (length == 0) return 0
        synchronized(readLock) {
            if (closed.get()) return -1
            reading.set(true)
            var failure: Throwable? = null
            try {
                while (position == chunk.size) {
                    val next = source.pull(65_536, scope)
                    if (next == null) {
                        close()
                        return -1
                    }
                    require(next.size <= 65_536) { "Invalid Python proxy stream chunk" }
                    chunk = next
                    position = 0
                    if (closed.get()) return -1
                }
                val count = minOf(length, chunk.size - position)
                chunk.copyInto(target, offset, position, position + count)
                position += count
                return count
            } catch (error: Throwable) {
                failure = error
                try {
                    close()
                } catch (closing: Throwable) {
                    if (error !== closing) error.addSuppressed(closing)
                }
                throw IOException("Python proxy stream failed", error)
            } finally {
                reading.set(false)
                try {
                    releaseSource()
                } catch (closing: Throwable) {
                    if (failure == null) throw closing
                    if (failure !== closing) failure.addSuppressed(closing)
                }
            }
        }
    }

    private fun releaseSource() {
        if (closed.get() && !reading.get() && released.compareAndSet(false, true)) {
            chunk = ByteArray(0)
            source.close()
        }
    }

    fun abandon() {
        released.set(true)
        closed.set(true)
        onClose(this)
        scope.close()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        onClose(this)
        try {
            scope.close()
        } finally {
            releaseSource()
        }
    }
}

private fun checkRange(bytes: ByteArray, offset: Int, length: Int) {
    if (offset < 0 || length < 0 || length > bytes.size - offset) throw IndexOutOfBoundsException()
}

private fun closeAll(values: Iterable<AutoCloseable>) {
    var failure: Throwable? = null
    for (value in values) {
        try {
            value.close()
        } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
        }
    }
    if (failure != null) throw failure
}
