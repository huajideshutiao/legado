package android.os

class CancellationSignal {
    private val lock = java.lang.Object()
    private var canceled = false
    private var cancelInProgress = false
    private var cancelListener: OnCancelListener? = null

    fun isCanceled(): Boolean = synchronized(lock) { canceled }

    fun throwIfCanceled() {
        if (isCanceled()) throw OperationCanceledException()
    }

    fun cancel() {
        val listener = synchronized(lock) {
            if (canceled) return
            canceled = true
            cancelInProgress = true
            cancelListener
        }
        try {
            listener?.onCancel()
        } finally {
            synchronized(lock) {
                cancelInProgress = false
                lock.notifyAll()
            }
        }
    }

    fun setOnCancelListener(listener: OnCancelListener?) {
        val callNow = synchronized(lock) {
            while (cancelInProgress) {
                try {
                    lock.wait()
                } catch (_: InterruptedException) {
                }
            }
            if (cancelListener === listener) return
            cancelListener = listener
            canceled && listener != null
        }
        if (callNow) listener?.onCancel()
    }

    fun interface OnCancelListener {
        fun onCancel()
    }
}

class OperationCanceledException : RuntimeException {
    constructor() : super()
    constructor(message: String?) : super(message)
}
