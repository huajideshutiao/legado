package io.legado.app.ui.book

import io.legado.app.data.entities.BookProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class SyncProgressConfirmation {
    private val _pending = MutableStateFlow<BookProgress?>(null)
    val pending = _pending.asStateFlow()

    fun callback(scope: CoroutineScope): (BookProgress) -> Unit = { progress ->
        scope.launch { _pending.value = progress }
    }

    fun clear() {
        _pending.value = null
    }

    fun consume(progress: BookProgress): Boolean = _pending.compareAndSet(progress, null)
}
