package xyz.botolog.ghostify.mstream

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Lightweight app-wide signal that the mStream account/sync settings changed.
 *
 * Settings emits after authentication, logout or enabling/disabling sync so the
 * Library can refresh its "On mStream" section immediately instead of waiting
 * for the app to be reopened.
 */
object MStreamRefreshBus {

    private val _requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val requests: SharedFlow<Unit> = _requests.asSharedFlow()

    fun requestRefresh() {
        _requests.tryEmit(Unit)
    }
}
