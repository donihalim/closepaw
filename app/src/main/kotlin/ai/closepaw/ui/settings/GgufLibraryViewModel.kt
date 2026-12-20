package ai.closepaw.ui.settings

import ai.closepaw.app.AppSettingsStore
import ai.closepaw.llm.GgufConfig
import ai.closepaw.llm.GgufRuntime
import ai.closepaw.llm.GgufFiles
import ai.closepaw.llm.GgufModel
import ai.closepaw.llm.GgufVariant
import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One transfer at a time, retained when switching tabs or rotating the phone. */
internal class GgufLibraryViewModel(app: Application) : AndroidViewModel(app) {
    private val directory = File(app.noBackupFilesDir, "gguf")
    private val library = GgufFiles(directory)
    private val runtime = GgufRuntime.shared
    val runtimeState = runtime.state
    var changingModel by mutableStateOf(false)
        private set
    private var job: Job? = null
    var catalog by mutableStateOf(emptyList<GgufModel>())
        private set
    var files by mutableStateOf(emptyList<String>())
        private set
    var ready by mutableStateOf(false)
        private set
    var transfer by mutableStateOf<Transfer?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var justAdded by mutableStateOf<String?>(null)
        private set

    data class Transfer(val label: String, val total: Long?, val repo: String? = null, val bytes: Long = 0L)

    fun load(config: GgufConfig) = changeModel { runtime.load(directory, config) }

    fun unload(config: GgufConfig) = changeModel { runtime.unload(config) }

    private fun changeModel(action: suspend () -> Unit) {
        if (changingModel) return
        viewModelScope.launch {
            changingModel = true
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Runtime failures stay visible across tab changes.
                if (runtimeState.value !is GgufRuntime.State.Failed) error = e.message
            } finally {
                changingModel = false
            }
        }
    }

    init {
        viewModelScope.launch {
            library.clearInterruptedCopies()
            files = library.list()
            try {
                catalog = withContext(Dispatchers.IO) {
                    app.assets.open("gguf-catalog.json").bufferedReader().use { GgufModel.parse(it.readText()) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Couldn’t open the download catalog. You can still import a GGUF file."
            }
            ready = true
        }
    }

    fun download(model: GgufModel, variant: GgufVariant) =
        start(Transfer("${model.name} · ${variant.quantization}", variant.bytes, model.repo)) {
            library.download(model, variant, it)
        }

    fun importFile(uri: Uri) = start(Transfer("Importing GGUF", null)) {
        library.importModel(getApplication(), uri, it)
    }

    private fun start(info: Transfer, copy: suspend ((Long) -> Unit) -> String) {
        if (!ready || transfer != null) return
        job = viewModelScope.launch {
            error = null
            transfer = info
            try {
                val name = copy { bytes -> transfer = info.copy(bytes = bytes) }
                files = library.list()
                justAdded = name
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = when (e) {
                    is IllegalStateException, is IllegalArgumentException -> e.message
                    else -> null
                } ?: "Couldn’t save this model. Check the connection and free storage, then retry."
            } finally {
                transfer = null
            }
        }
    }

    fun acknowledgeAddition() { justAdded = null }

    fun cancel() { job?.cancel() }

    fun remove(name: String) {
        if (changingModel || (runtimeState.value as? GgufRuntime.State.Loaded)?.config?.file == name) return
        viewModelScope.launch {
            try {
                library.delete(name)
                AppSettingsStore(getApplication()).forgetGgufSettings(name)
                files = library.list()
                error = null
            } catch (e: IllegalStateException) {
                error = e.message
            }
        }
    }
}
