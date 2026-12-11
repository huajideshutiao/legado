package io.legado.app.help.compat

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 界面只在活 root 内注册；无头进程没有 presenter，调用方立即得到能力错误。 */
object CatVodDialogRequests {
    private val lock = SynchronizedObject()
    private var presenter: Presenter? = null

    fun register(owner: Presenter) = synchronized(lock) {
        check(presenter == null) { "CatVod dialog UI is already registered" }
        presenter = owner
    }

    fun unregister(owner: Presenter) {
        synchronized(lock) { if (presenter === owner) presenter = null }
        owner.close()
    }

    fun open(optionsJson: String, callback: (suspend (String) -> String?)?): Request {
        val options = CatVodDialogOptions.parse(optionsJson, callback != null)
        return synchronized(lock) {
            (presenter ?: throw UnsupportedOperationException("CatVod dialog requires an active UI"))
                .open(options, callback)
        }
    }

    class Request internal constructor(
        val options: CatVodDialogOptions,
        val callback: (suspend (String) -> String?)?,
    ) {
        val result = CompletableDeferred<String?>()
        private val actionLock = SynchronizedObject()
        private var action: Job? = null

        init {
            result.invokeOnCompletion { synchronized(actionLock) { action?.cancel(); action = null } }
        }

        fun trackAction(job: Job) = synchronized(actionLock) {
            if (result.isCompleted) job.cancel()
            else {
                check(action?.isActive != true) { "Dialog action is already running" }
                action = job
            }
        }

        fun cancel() {
            result.cancel(CancellationException("CatVod dialog request canceled"))
        }
    }

    class Presenter {
        private val lock = SynchronizedObject()
        private val _requests = MutableStateFlow<List<Request>>(emptyList())
        val requests: StateFlow<List<Request>> = _requests.asStateFlow()
        private var closed = false

        internal fun open(options: CatVodDialogOptions, callback: (suspend (String) -> String?)?): Request = synchronized(lock) {
            check(!closed) { "CatVod dialog UI was disposed" }
            val request = Request(options, callback)
            request.result.invokeOnCompletion {
                synchronized(lock) { _requests.value = _requests.value.filterNot { it === request } }
            }
            _requests.value += request
            request
        }

        internal fun close() {
            val pending = synchronized(lock) {
                closed = true
                _requests.value.also { _requests.value = emptyList() }
            }
            pending.forEach { it.result.completeExceptionally(IllegalStateException("CatVod dialog UI was disposed")) }
        }
    }
}
