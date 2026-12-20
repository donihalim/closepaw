package ai.closepaw.llm

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One resident llama.cpp engine for the app process. Session clients borrow the
 * handle for a complete turn. Only explicit library actions change residency.
 * Native start() clears the previous turn's memory before evaluating a prompt.
 */
internal class GgufRuntime(
    private val open: (ByteArray) -> Long = { GgufNative.open(it) },
    private val close: (Long) -> Unit = { GgufNative.close(it) },
) {
    companion object {
        val shared = GgufRuntime()
    }

    sealed interface State {
        data object Unloaded : State
        data class Loading(val config: GgufConfig) : State
        data class Loaded(val config: GgufConfig, val generating: Boolean = false) : State
        data object Unloading : State
        data class Failed(val config: GgufConfig, val message: String) : State
    }

    private val lock = Mutex()
    private val mutableState = MutableStateFlow<State>(State.Unloaded)
    val state = mutableState.asStateFlow()
    private var handle = 0L

    fun isLoaded(config: GgufConfig) = (state.value as? State.Loaded)?.config == config

    suspend fun load(directory: File, config: GgufConfig) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (isLoaded(config)) return@withLock
            mutableState.value = State.Loading(config)
            try {
                // Free the old context before allocating the replacement on a phone.
                releaseLocked()
                handle = open(config.nativeOptions(directory))
                check(handle != 0L) { "Couldn’t open the model. Try a smaller model or context." }
                mutableState.value = State.Loaded(config)
            } catch (e: Exception) {
                mutableState.value = State.Failed(config, e.message ?: "Couldn’t load the model.")
                throw e
            }
        }
    }

    suspend fun unload(config: GgufConfig) = withContext(Dispatchers.IO) {
        lock.withLock {
            // An old UI action must never take down a newer model.
            if (!isLoaded(config)) return@withLock
            mutableState.value = State.Unloading
            releaseLocked()
            mutableState.value = State.Unloaded
        }
    }

    private fun releaseLocked() {
        if (handle != 0L) close(handle)
        handle = 0L
    }

    suspend fun <T> withModel(config: GgufConfig, generate: suspend (Long) -> T): T = lock.withLock {
        currentCoroutineContext().ensureActive()
        check(isLoaded(config)) { "Load this session’s model and settings in LLM & Authentication → Local." }
        mutableState.value = State.Loaded(config, generating = true)
        try {
            generate(handle)
        } finally {
            mutableState.value = State.Loaded(config)
        }
    }
}
