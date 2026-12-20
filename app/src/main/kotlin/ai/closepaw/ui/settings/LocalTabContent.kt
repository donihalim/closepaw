package ai.closepaw.ui.settings

import ai.closepaw.app.AppSettingsStore
import ai.closepaw.llm.GgufConfig
import ai.closepaw.llm.GgufRuntime
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun LocalTabContent(
    saved: GgufConfig?,
    enabled: Boolean,
    onLocalModelChange: (LocalModelOption) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current as ViewModelStoreOwner
    val library = remember(owner) { ViewModelProvider(owner)[GgufLibraryViewModel::class.java] }
    val settings = remember(context) { AppSettingsStore(context) }
    val files = library.files
    var draft by remember(saved) { mutableStateOf(saved) }
    var remove by remember { mutableStateOf<String?>(null) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(library::importFile)
    }
    fun contextLimit(name: String) = library.catalog.modelFor(name)?.context ?: 65536
    fun limitContext(config: GgufConfig): GgufConfig {
        val limit = minOf(config.context, contextLimit(config.file))
        return config.copy(context = limit, output = minOf(config.output, limit / 2))
    }
    val runtime by library.runtimeState.collectAsState()
    val loaded = runtime as? GgufRuntime.State.Loaded
    val busy = library.changingModel || loaded?.generating == true
    var seed by remember(draft?.file, draft?.seed) { mutableStateOf(draft?.seed?.toString() ?: "-1") }
    val validSeed = (seed.toIntOrNull() ?: -2) >= -1
    fun configFor(name: String) = limitContext(settings.ggufSettings(name))
    fun load(config: GgufConfig) {
        if (busy) return
        draft = config
        onLocalModelChange(LocalModelOption.imported(config))
        library.load(config)
    }
    LocalModelPicker(
        library = library,
        selected = draft?.file,
        saved = saved?.file,
        onSelect = { name ->
            if (draft?.file != name) draft = configFor(name)
        },
        onRemove = { remove = it },
        runtime = runtime,
        canChange = { file -> !busy && (file != draft?.file || validSeed || loaded?.config?.file == file) },
        onLoad = { file ->
            val current = draft?.takeIf { it.file == file }
            load(current?.copy(seed = seed.toInt()) ?: configFor(file))
        },
        onUnload = { loaded?.let { library.unload(it.config) } },
    )
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        (runtime as? GgufRuntime.State.Failed)?.let {
            Text("${it.config.displayName} · ${it.message}", color = MaterialTheme.colorScheme.error)
        }
        library.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        OutlinedButton(
            onClick = { picker.launch(arrayOf("*/*")) },
            enabled = library.ready && library.transfer == null,
        ) { Text("Import GGUF model") }
        draft?.let { config ->
            val title = library.catalog.modelFor(config.file)?.let { model ->
                val variant = model.variants.first { it.localName == config.file }
                "${model.name} · ${variant.quantization}"
            } ?: config.displayName
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text("Larger contexts use more memory. Choose a model with tool support for automation.", style = MaterialTheme.typography.bodySmall)
            NumberChoice("Max context tokens", config.context, listOf(2048, 4096, 8192, 16384, 32768, 65536).filter {
                it <= contextLimit(config.file)
            }) {
                draft = config.copy(context = it, output = minOf(it / 2, config.output))
            }
            NumberChoice("Max output tokens", config.output, listOf(128, 256, 512, 1024, 2048, 4096, 8192).filter { it <= config.context / 2 }) {
                draft = config.copy(output = it)
            }
            TuningSlider("Temperature", config.temperature, 0f..2f) { draft = config.copy(temperature = it) }
            TextButton(onClick = { advanced = !advanced }) {
                Text(if (advanced) "Hide advanced settings" else "Sampling and runtime settings")
            }
            if (advanced) {
                TuningSlider("Top K", config.topK.toFloat(), 0f..200f, true) { draft = config.copy(topK = it.toInt()) }
                TuningSlider("Top P", config.topP, 0.01f..1f) { draft = config.copy(topP = it) }
                TuningSlider("Min P", config.minP, 0f..1f) { draft = config.copy(minP = it) }
                TuningSlider("Repeat penalty", config.repeat, 0.5f..2f) { draft = config.copy(repeat = it) }
                TuningSlider("Frequency penalty", config.frequency, -2f..2f) { draft = config.copy(frequency = it) }
                TuningSlider("Presence penalty", config.presence, -2f..2f) { draft = config.copy(presence = it) }
                OutlinedTextField(seed, { seed = it }, label = { Text("Seed (−1 for random)") },
                    isError = !validSeed, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("Larger contexts and batches use more RAM. Agent prompts can require 16K tokens or more.", style = MaterialTheme.typography.bodySmall)
                NumberChoice("Batch size", config.batch, listOf(32, 64, 128, 256, 512, 1024)) {
                    draft = config.copy(batch = it)
                }
                TuningSlider("CPU threads", config.threads.toFloat(), 1f..16f, true) { draft = config.copy(threads = it.toInt()) }
                TextButton(onClick = {
                    draft = limitContext(GgufConfig(config.file))
                    seed = "-1"
                }) { Text("Reset tuning") }
            }
            val available = config.file in files
            if (library.ready && !available) Text("Select an available model.", color = MaterialTheme.colorScheme.error)
            val applied = enabled && saved == config && seed.toIntOrNull() == config.seed
            if (!applied || loaded?.config != config) {
                Button(
                    enabled = available && validSeed && !busy,
                    onClick = { load(config.copy(seed = seed.toInt())) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(when {
                        loaded?.config?.file != config.file -> "Load model"
                        loaded.config == config && seed.toIntOrNull() == config.seed -> "Use loaded model"
                        else -> "Apply and reload"
                    })
                }
            }
            Text("Unload frees memory and keeps your file and settings. Start a new session after changing models or settings.", style = MaterialTheme.typography.bodySmall)
        }
    }
    remove?.let { name ->
        AlertDialog(
            onDismissRequest = { remove = null },
            title = { Text("Remove ${name.substringAfter('_')}?") },
            text = { Text("This deletes ClosePaw’s copy. Sessions using this file will no longer load.") },
            confirmButton = { TextButton(onClick = {
                remove = null
                if (draft?.file == name) draft = saved
                library.remove(name)
            }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun NumberChoice(label: String, value: Int, choices: List<Int>, change: (Int) -> Unit) {
    SettingsDropdown(label, value.toString(), Icons.Outlined.Memory, choices, { it == value }, change, { Text(it.toString()) })
}

@Composable
private fun TuningSlider(
    label: String, value: Float, range: ClosedFloatingPointRange<Float>, integer: Boolean = false,
    change: (Float) -> Unit,
) {
    Column {
        val display = if (integer) value.toInt().toString() else String.format(Locale.ROOT, "%.2f", value)
        Text("$label  ·  $display", style = MaterialTheme.typography.labelLarge)
        Slider(value, { change(if (integer) it.roundToInt().toFloat() else (it * 100).roundToInt() / 100f) }, valueRange = range)
    }
}
