package eu.kanade.tachiyomi.source.model

import eu.kanade.tachiyomi.network.ProgressListener
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.jvm.JvmName

open class Page(
    var url: String = "",
    var imageUrl: String? = null,
    /**
     * Key of the music playing while this page is shown. Consecutive pages with the same key are one track;
     * `null` for no music.
     *
     * @since tachiyomix 1.7
     */
    var musicKey: String? = null,
) : ProgressListener {

    private var legacyIndex: Int? = null

    open val index: Int
        get() = legacyIndex ?: error(NO_INDEX)

    // Android-only: it points at a downloaded file. Kept because old extensions construct pages with it.
    var uri: PlatformUri? = null

    /** For the app, which numbers pages itself. */
    constructor(index: Int, url: String, imageUrl: String?, musicKey: String?) : this(url, imageUrl, musicKey) {
        legacyIndex = index
    }

    constructor(
        index: Int,
        url: String = "",
        imageUrl: String? = null,
        uri: PlatformUri? = null,
    ) : this(url, imageUrl) {
        legacyIndex = index
        this.uri = uri
    }

    val number: Int
        get() = index + 1

    private val _statusFlow = MutableStateFlow<State>(State.Queue)

    val statusFlow: StateFlow<State> = _statusFlow.asStateFlow()

    @get:JvmName("getStatus")
    @set:JvmName("setStatus")
    var state: State
        get() = _statusFlow.value
        set(value) {
            _statusFlow.value = value
            onStatusChanged()
        }

    /** Status as an Int code, see the constants in the companion object. */
    @get:JvmName("getStatusCode")
    @set:JvmName("setStatusCode")
    var status: Int
        get() = stateToCode(_statusFlow.value)
        set(value) {
            _statusFlow.value = codeToState(value)
            onStatusChanged()
        }

    private val _progressFlow = MutableStateFlow(0)

    val progressFlow: StateFlow<Int> = _progressFlow.asStateFlow()

    var progress: Int
        get() = _progressFlow.value
        set(value) {
            _progressFlow.value = value
            statusCallback?.invoke(this)
        }

    private var statusSink: MutableSharedFlow<Int>? = null

    private var statusCallback: ((Page) -> Unit)? = null

    override fun update(
        bytesRead: Long,
        contentLength: Long,
        done: Boolean,
    ) {
        progress = if (contentLength > 0) {
            (100 * bytesRead / contentLength).toInt()
        } else {
            -1
        }
    }

    fun setStatusFlow(flow: MutableSharedFlow<Int>?) {
        this.statusSink = flow
    }

    fun setStatusCallback(f: ((Page) -> Unit)?) {
        statusCallback = f
    }

    private fun onStatusChanged() {
        statusSink?.tryEmit(stateToCode(_statusFlow.value))
        statusCallback?.invoke(this)
    }

    private fun stateToCode(value: State): Int = when (value) {
        State.Queue -> QUEUE
        State.LoadPage -> LOAD_PAGE
        State.DownloadImage -> DOWNLOAD_IMAGE
        State.Ready -> READY
        is State.Error -> ERROR
    }

    private fun codeToState(code: Int): State = when (code) {
        LOAD_PAGE -> State.LoadPage
        DOWNLOAD_IMAGE -> State.DownloadImage
        READY -> State.Ready
        ERROR -> State.Error(Exception("Page failed to load"))
        else -> State.Queue
    }

    sealed interface State {
        data object Queue : State
        data object LoadPage : State
        data object DownloadImage : State
        data object Ready : State
        data class Error(val error: Throwable) : State
    }

    companion object {
        const val QUEUE = 0
        const val LOAD_PAGE = 1
        const val DOWNLOAD_IMAGE = 2
        const val READY = 3
        const val ERROR = 4
    }
}

private const val NO_INDEX = "Page has no index: made without one, as tachiyomix 1.7 allows"
