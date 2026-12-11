package io.legado.desktop.help.tvbox

import com.github.catvod.Runtime
import com.github.catvod.crawler.Spider
import com.github.catvod.net.Net
import com.github.catvod.utils.Dialog
import com.github.catvod.utils.Js
import com.github.catvod.utils.Local
import io.legado.app.constant.AppLog
import io.legado.app.help.compat.CatVodRuntimeHosts
import io.legado.app.help.compat.CompatModule
import io.legado.app.help.compat.CompatPacks
import io.legado.app.help.tvbox.TvBoxSite
import io.legado.desktop.desktopAppClassLoader
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.net.URLClassLoader
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 一个站点一个 CPython 进程；可选包之外不带 Py4J 依赖，也不在启动期创建进程。 */
object DesktopPythonRuntime {
    private val lock = Any()
    private val slots = HashMap<String, Slot>()
    private val retiring = HashSet<Slot>()
    private var shuttingDown = false

    init {
        java.lang.Runtime.getRuntime().addShutdownHook(Thread({
            synchronized(lock) { shuttingDown = true }
            clear()
        }, "tvbox-python-shutdown"))
    }

    private val py4jLoader by lazy {
        val root = CompatPacks.directory(CompatModule.PYTHON).canonicalFile
        val jar = runtimeFile(root, "java/py4j.jar")
        URLClassLoader(arrayOf(jar.toURI().toURL()), desktopAppClassLoader)
    }

    fun spider(site: TvBoxSite, baseUrl: String): Spider {
        require(site.isPySpider) { "TVBox Python runtime requires a .py API: ${site.api}" }
        CompatPacks.require(CompatModule.PYTHON)
        var owner = false
        var previous: Slot? = null
        val slot = synchronized(lock) {
            check(!shuttingDown) { "Python runtime is shutting down" }
            slots[site.key]?.takeIf { it.site == site && it.baseUrl == baseUrl } ?: Slot(site, baseUrl).also {
                previous = slots.put(site.key, it)
                previous?.let(retiring::add)
                owner = true
            }
        }
        if (owner) {
            try {
                previous?.let(::cancel)
                val session = ProcessPythonSession(site, baseUrl, py4jLoader)
                slot.attach(session)
                val spider = DesktopPythonSpider(session) {
                    synchronized(lock) { if (slots[site.key] === slot) slots.remove(site.key) }
                }
                spider.siteKey = site.key
                slot.spider.set(spider)
                session.start(spider.js)
                spider.net = session.host().net()
                spider.local = session.host().local()
                spider.init(CatVodRuntimeHosts.get().appContext, site.ext)
                if (!slot.result.complete(spider)) session.stop(false)
            } catch (error: Throwable) {
                slot.result.completeExceptionally(error)
                try {
                    slot.session.get()?.abort()
                } catch (closing: Throwable) {
                    if (error !== closing) error.addSuppressed(closing)
                }
                synchronized(lock) { if (slots[site.key] === slot) slots.remove(site.key) }
                throw error
            }
        }
        return await(slot.result)
    }

    fun findBySiteKey(siteKey: String): Spider? = synchronized(lock) {
        slots[siteKey]?.result?.takeIf { it.isDone && !it.isCompletedExceptionally }?.getNow(null)
    }

    fun clear() {
        val pending = synchronized(lock) {
            (slots.values + retiring).toSet().also {
                retiring.addAll(it)
                slots.clear()
            }
        }
        var failure: Throwable? = null
        for (slot in pending) {
            try {
                cancel(slot)
            } catch (error: Throwable) {
                failure = combine(failure, error)
            }
        }
        failure?.let { throw it }
    }

    private fun cancel(slot: Slot) {
        try {
            slot.cancel()
        } finally {
            synchronized(lock) { retiring.remove(slot) }
        }
    }

    private class Slot(val site: TvBoxSite, val baseUrl: String) {
        val result = CompletableFuture<DesktopPythonSpider>()
        val session = AtomicReference<ProcessPythonSession?>()
        val spider = AtomicReference<DesktopPythonSpider?>()
        private val canceled = AtomicBoolean()

        fun attach(value: ProcessPythonSession) {
            session.set(value)
            if (canceled.get()) {
                value.abort()
                throw CancellationException("Python spider creation was canceled")
            }
        }

        fun cancel() {
            canceled.set(true)
            result.completeExceptionally(CancellationException("Python spider was cleared"))
            val current = spider.get()
            if (current != null) current.destroy() else session.get()?.stop(true)
        }
    }

    private fun <T> await(future: CompletableFuture<T>): T = try {
        future.get()
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        throw error
    } catch (error: ExecutionException) {
        throw error.cause ?: error
    }
}

/** 所有 public 方法仅供本进程持有 token 的 CPython 侧通过真实 Py4J 调用。 */
class PythonGatewayEntryPoint internal constructor(
    site: TvBoxSite,
    baseUrl: String,
    private val root: File,
    private val script: Js,
    private val configure: (Int) -> Unit,
    private val register: (PythonBridge) -> Unit,
    private val fail: (String) -> Unit,
) : AutoCloseable {
    private val host = CatVodRuntimeHosts.get()
    private val net: Net
    private val local: Local
    private val dialog = Dialog()
    private val streams = PythonStreams()
    private val configured = AtomicBoolean()
    private val registered = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val config: String

    init {
        Runtime.set(host.appContext)
        net = Net(CatVodRuntimeHosts.cookies(host), site.key)
        local = Local(site.key)
        val resolved = if (baseUrl.isBlank()) site.api else java.net.URI(baseUrl).resolve(site.api).toString()
        val uri = runCatching { java.net.URI(resolved) }.getOrNull()
        val api = when {
            uri?.scheme != null -> resolved
            File(resolved).isAbsolute -> File(resolved).canonicalPath
            File(root, resolved).isFile -> File(root, resolved).canonicalPath
            else -> resolved
        }
        config = JSONObject()
            .put("api", api)
            .put("cache", File(root, "python-cache").absolutePath)
            .put("runtimeRoot", root.absolutePath)
            .put("siteKey", site.key)
            .toString()
    }

    fun configJson(): String = config
    fun net(): Net = net
    fun local(): Local = local
    fun js(): Js = script
    fun dialog(): Dialog = dialog
    fun streams(): PythonStreams = streams
    fun getUserAgent(): String = host.userAgent()
    fun activity(): android.app.Activity? = Runtime.activity()
    fun proxyUrl(local: Boolean): String = com.github.catvod.Proxy.getUrl(local)
    fun danmakuUrl(siteKey: String, id: String): String = Spider.danmakuUrl(siteKey, id)

    fun configureCallback(port: Int) {
        require(port in 1..65535) { "Invalid Py4J loopback callback port" }
        check(configured.compareAndSet(false, true)) { "Py4J callback was configured twice" }
        configure(port)
    }

    fun register(bridge: PythonBridge) {
        check(configured.get() && registered.compareAndSet(false, true)) { "Invalid Python callback registration" }
        register.invoke(bridge)
    }

    fun failed(message: String) {
        fail(message)
    }

    fun proxyResult(status: Int, mime: String, body: Any, headersJson: String?): Array<Any?> {
        require(status in 100..599) { "Invalid Python proxy HTTP status" }
        val stream = when (body) {
            is InputStream -> body
            is ByteArray -> ByteArrayInputStream(body)
            is String -> body.byteInputStream(Charsets.UTF_8)
            is PythonProxyStream -> streams.body(body)
            else -> throw IllegalArgumentException("Python proxy body requires text, bytes or InputStream")
        }
        try {
            val headers = headersJson?.let { json ->
                val value = JSONObject(json)
                buildMap<String, String> {
                    value.keys().forEach { key ->
                        val header = value.get(key)
                        require(header is String) { "Python proxy headers require strings" }
                        put(key, header)
                    }
                }
            }
            return arrayOf(status, mime, stream, headers)
        } catch (error: Throwable) {
            try {
                stream.close()
            } catch (closing: Throwable) {
                if (error !== closing) error.addSuppressed(closing)
            }
            throw error
        }
    }

    internal fun cancelIo() = cleanup(listOf({ dialog.close() }, { script.close() }, { streams.cancel() }, { net.close() }))
    internal fun closeBodies() = streams.close()
    internal fun abandonBodies() = streams.abandon()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        cleanup(listOf({ cancelIo() }, { streams.close() }))
    }
}

private class ProcessPythonSession(
    private val site: TvBoxSite,
    private val baseUrl: String,
    private val loader: URLClassLoader,
) : PythonSession {
    private val stateLock = Any()
    private val closed = AtomicBoolean()
    private val terminated = CountDownLatch(1)
    private val ready = CompletableFuture<PythonBridge>()
    private val gatewayStopped = CountDownLatch(1)
    private val executor = Executors.newCachedThreadPool { action ->
        Thread(action, "tvbox-python-call-${site.key}").apply { isDaemon = true }
    }
    private var entry: PythonGatewayEntryPoint? = null
    private var gateway: Any? = null
    private var gatewayStarted = false
    private var process: Process? = null
    private var logThread: Thread? = null
    @Volatile private var callback: PythonBridge? = null

    fun host(): PythonGatewayEntryPoint = checkNotNull(entry)

    fun start(js: Js) {
        synchronized(stateLock) {
            check(!closed.get()) { "Python spider was closed before startup" }
            val root = CompatPacks.directory(CompatModule.PYTHON).canonicalFile
            val python = if (System.getProperty("os.name").startsWith("Windows", true)) "python" else "python3"
            val script = runtimeFile(root, "python/bridge/entry.py")
            val token = ByteArray(32).let {
                SecureRandom().nextBytes(it)
                Base64.getUrlEncoder().withoutPadding().encodeToString(it)
            }
            entry = PythonGatewayEntryPoint(
                site, baseUrl, root, js, ::configureCallback,
                { callback = it; ready.complete(it) },
                { ready.completeExceptionally(IllegalStateException(it)) },
            )
            gateway = newGateway(checkNotNull(entry), token)
            val server = checkNotNull(gateway)
            withLoader { reflect(server, "start") }
            gatewayStarted = true
            val port = (reflect(server, "getListeningPort") as Number).toInt()
            check(port in 1..65535) { "Py4J did not bind a loopback port" }
            val child = ProcessBuilder(python, "-I", "-B", "-u", script.absolutePath)
                .directory(File(root, "python"))
                .redirectErrorStream(true)
                .start()
            process = child
            logThread = Thread({ consumeOutput(child) }, "tvbox-python-output-${site.key}").apply {
                isDaemon = true
                start()
            }
            child.onExit().thenAccept { stopped ->
                val error = IllegalStateException("TVBox Python ${site.key} exited (code=${stopped.exitValue()})")
                ready.completeExceptionally(error)
                if (!closed.get()) {
                    try {
                        abort()
                    } catch (closing: Throwable) {
                        error.addSuppressed(closing)
                    }
                    AppLog.put(error.message, error, tag = "TvBoxPython")
                }
            }
            val rootText = Base64.getEncoder().encodeToString(root.absolutePath.toByteArray(Charsets.UTF_8))
            val bootstrap = JSONObject().put("port", port).put("token", token).put("rootUtf8", rootText)
            child.outputStream.write((bootstrap.toString() + "\n").toByteArray(Charsets.UTF_8))
            child.outputStream.flush()
        }
        try {
            ready.get()
            if (closed.get()) throw CancellationException("Python spider was closed during startup")
        } catch (error: InterruptedException) {
            try {
                abort()
            } finally {
                Thread.currentThread().interrupt()
            }
            throw error
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
    }

    override fun <T> call(action: (PythonBridge) -> T): T {
        check(!closed.get()) { "Python spider is closed" }
        val bridge = checkNotNull(callback) { "Python spider is not initialized" }
        val pending = executor.submit(Callable { action(bridge) })
        return try {
            pending.get()
        } catch (error: InterruptedException) {
            pending.cancel(true)
            try {
                abort()
            } catch (closing: Throwable) {
                if (error !== closing) error.addSuppressed(closing)
            } finally {
                Thread.currentThread().interrupt()
            }
            throw error
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
    }

    private fun newGateway(entry: PythonGatewayEntryPoint, token: String): Any = withLoader {
        val type = loader.loadClass("py4j.GatewayServer\$GatewayServerBuilder")
        val builder = type.getConstructor(Any::class.java).newInstance(entry)
        val loopback = InetAddress.getByName("127.0.0.1")
        reflect(builder, "javaPort", arrayOf(Int::class.javaPrimitiveType!!), 0)
        reflect(builder, "javaAddress", arrayOf(InetAddress::class.java), loopback)
        reflect(builder, "callbackClient", arrayOf(Int::class.javaPrimitiveType!!, InetAddress::class.java, String::class.java), 0, loopback, token)
        reflect(builder, "authToken", arrayOf(String::class.java), token)
        val server = checkNotNull(reflect(builder, "build"))
        val listenerType = loader.loadClass("py4j.GatewayServerListener")
        val listener = java.lang.reflect.Proxy.newProxyInstance(loader, arrayOf(listenerType)) { proxy, method, args ->
            when (method.name) {
                "serverStopped" -> { gatewayStopped.countDown(); null }
                "serverError" -> { ready.completeExceptionally(args!![0] as Throwable); null }
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "TVBox Python gateway lifecycle listener"
                else -> null
            }
        }
        reflect(server, "addListener", arrayOf(listenerType), listener)
        server
    }

    private fun configureCallback(port: Int) {
        val server = checkNotNull(gateway) { "Python gateway not started" }
        reflect(server, "resetCallbackClient", arrayOf(InetAddress::class.java, Int::class.javaPrimitiveType!!), InetAddress.getByName("127.0.0.1"), port)
    }

    override fun closeHelpers() {
        if (closed.get()) return
        cleanup(listOf(
            { entry?.cancelIo() },
            { call { bridge -> cleanup(listOf({ entry?.closeBodies() }, { bridge.closeHelpers() })) } },
        ))
    }

    override fun stop(destroy: Boolean) = stop(destroy, false)
    fun abort() = stop(false, true)

    private fun stop(destroy: Boolean, force: Boolean) {
        if (!closed.compareAndSet(false, true)) {
            uninterruptible { terminated.await() }
            return
        }
        var failure: Throwable? = null
        var interrupted = Thread.interrupted()
        try {
            ready.completeExceptionally(CancellationException("Python spider closed"))
            synchronized(stateLock) {
                try {
                    entry?.cancelIo()
                } catch (error: Throwable) {
                    failure = combine(failure, error)
                }
                if (!force && callback != null && process?.isAlive == true) {
                    val closing = executor.submit(Callable {
                        cleanup(listOf(
                            { entry?.closeBodies() },
                            { if (destroy) callback!!.destroy() else callback!!.release() },
                        ))
                    })
                    try {
                        closing.get(5, TimeUnit.SECONDS)
                    } catch (error: InterruptedException) {
                        interrupted = true
                        closing.cancel(true)
                        failure = combine(failure, error)
                    } catch (error: ExecutionException) {
                        failure = combine(failure, error.cause ?: error)
                    } catch (error: TimeoutException) {
                        closing.cancel(true)
                        failure = combine(failure, IllegalStateException("Python spider did not finish cleanup", error))
                    }
                }
                try {
                    process?.outputStream?.close()
                } catch (error: Throwable) {
                    failure = combine(failure, error)
                }
                process?.let { child ->
                    if (force || interrupted) child.destroyForcibly()
                    if (!uninterruptible { child.waitFor(5, TimeUnit.SECONDS) }) child.destroyForcibly()
                    uninterruptible { child.waitFor() }
                }
                try {
                    entry?.abandonBodies()
                    entry?.close()
                } catch (error: Throwable) {
                    failure = combine(failure, error)
                }
                gateway?.let { server ->
                    try {
                        reflect(server, "shutdown")
                        if (gatewayStarted) uninterruptible { gatewayStopped.await() }
                    } catch (error: Throwable) {
                        failure = combine(failure, error)
                    }
                }
                executor.shutdownNow()
                uninterruptible { executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS) }
                logThread?.let { thread -> uninterruptible { thread.join() } }
            }
        } finally {
            terminated.countDown()
            if (interrupted) Thread.currentThread().interrupt()
        }
        failure?.let { throw it }
    }

    private fun consumeOutput(child: Process) {
        try {
            child.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { AppLog.put("TVBox Python [${site.key}]: $it", tag = "TvBoxPython") }
            }
        } catch (error: java.io.IOException) {
            if (!closed.get()) AppLog.put("TVBox Python output read failed", error, tag = "TvBoxPython")
        }
    }

    private fun <T> withLoader(action: () -> T): T {
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = loader
        return try { action() } finally { thread.contextClassLoader = previous }
    }
}

private fun runtimeFile(root: File, path: String): File {
    val file = File(root, path).canonicalFile
    require(file.toPath().startsWith(root.toPath())) { "Python runtime file escapes the validated generation root" }
    check(file.isFile) { "Python compatibility pack is missing $path" }
    return file
}

private fun reflect(target: Any, name: String, types: Array<Class<*>> = emptyArray(), vararg args: Any?): Any? = try {
    target.javaClass.getMethod(name, *types).invoke(target, *args)
} catch (error: InvocationTargetException) {
    throw error.targetException
}

private fun combine(first: Throwable?, next: Throwable): Throwable {
    if (first == null) return next
    if (first !== next) first.addSuppressed(next)
    return first
}

private fun cleanup(actions: List<() -> Unit>) {
    var failure: Throwable? = null
    for (action in actions) {
        try { action() } catch (error: Throwable) { failure = combine(failure, error) }
    }
    failure?.let { throw it }
}

private fun <T> uninterruptible(wait: () -> T): T {
    var interrupted = false
    try {
        while (true) {
            try {
                return wait()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}
