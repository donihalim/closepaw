package ai.closepaw.ui.settings

import ai.closepaw.app.AppSettingsStore
import ai.closepaw.llm.GgufConfig
import ai.closepaw.llm.GgufFiles
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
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
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun LocalTabContent(
    saved: GgufConfig?,
    enabled: Boolean,
    onLocalModelChange: (LocalModelOption) -> Unit,
    modelLoadingStatus: ModelLoadingStatus,
) {
    val context = LocalContext.current
    val library = remember(context) { GgufFiles(File(context.noBackupFilesDir, "gguf")) }
    val settings = remember(context) { AppSettingsStore(context) }
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf(emptyList<String>()) }
    var draft by remember(saved) { mutableStateOf(saved) }
    var copied by remember { mutableStateOf<Long?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var remove by remember { mutableStateOf<String?>(null) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(library) { files = library.list() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            error = null
            copied = 0L
            try {
                val name = library.importModel(context, uri) { copied = it }
                files = library.list()
                draft = GgufConfig(name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Import failed. Check the file and available storage."
            } finally {
                copied = null
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("On-device inference", style = MaterialTheme.typography.titleMedium)
        Text(
            "Import a trusted GGUF instruct model with tool calling. ClosePaw copies the file to private storage and uses the accessibility tree for local tasks. Large models can be slow or run out of memory.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (enabled) Text("Selected · ${saved?.displayName ?: "Liquid LFM"}", color = MaterialTheme.colorScheme.primary)
        OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = copied == null) { Text("Import GGUF model") }
        copied?.let {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Copying · ${it / 1048576} MiB")
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (files.isNotEmpty()) {
            FileChoice("Model", draft?.file, files) { name ->
                draft = settings.ggufSettings(name)
            }
        }
        draft?.let { config ->
            Text("Larger contexts use more RAM. Stay within your model’s supported limit.", style = MaterialTheme.typography.bodySmall)
            NumberChoice("Max context tokens", config.context, listOf(2048, 4096, 8192, 16384, 32768, 65536)) {
                draft = config.copy(context = it, output = minOf(it / 2, config.output))
            }
            NumberChoice("Max output tokens", config.output, listOf(128, 256, 512, 1024, 2048, 4096, 8192).filter { it <= config.context / 2 }) {
                draft = config.copy(output = it)
            }
            TuningSlider("Temperature", config.temperature, 0f..2f) { draft = config.copy(temperature = it) }
            TextButton(onClick = { advanced = !advanced }) {
                Text(if (advanced) "Hide advanced settings" else "Sampling and runtime settings")
            }
            var seed by remember(config.file, config.seed) { mutableStateOf(config.seed.toString()) }
            val validSeed = (seed.toIntOrNull() ?: -2) >= -1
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
                    draft = GgufConfig(config.file)
                    seed = "-1"
                }) { Text("Reset tuning") }
            }
            val available = config.file in files
            if (!available) Text("Select an available model.", color = MaterialTheme.colorScheme.error)
            val selected = enabled && saved == config && seed.toIntOrNull() == config.seed
            Button(
                enabled = available && validSeed && copied == null && !selected,
                onClick = { onLocalModelChange(LocalModelOption.imported(config.copy(seed = seed.toInt()))) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (selected) "Selected for new sessions" else "Use local model") }
            Text("Start a new session after changing settings. Use the original settings to resume a saved session.", style = MaterialTheme.typography.bodySmall)
        }
        ModelLoadingStatusIndicator(status = modelLoadingStatus)
        val unused = files.filter { it != saved?.file }
        if (unused.isNotEmpty()) {
            FileChoice("Remove an unused copy", null, unused) { remove = it }
        }
        TextButton(onClick = { onLocalModelChange(AVAILABLE_LOCAL_MODELS.first()) }, enabled = copied == null) {
            Text("Download and use Liquid LFM instead")
        }
    }
    remove?.let { name ->
        AlertDialog(
            onDismissRequest = { remove = null },
            title = { Text("Remove ${name.substringAfter('_')}?") },
            text = { Text("This deletes ClosePaw’s copy. Sessions using this file will no longer load.") },
            confirmButton = { TextButton(onClick = {
                remove = null
                scope.launch {
                    try {
                        library.delete(name)
                        settings.forgetGgufSettings(name)
                        files = library.list()
                        if (draft?.file == name) draft = saved
                    } catch (e: IllegalStateException) {
                        error = e.message
                    }
                }
            }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun FileChoice(label: String, value: String?, choices: List<String>, change: (String) -> Unit) {
    SettingsDropdown(
        label, value?.substringAfter('_') ?: "None", Icons.Outlined.Memory, choices,
        { it == value }, change, { Text(it.substringAfter('_')) },
    )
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
