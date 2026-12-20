package ai.closepaw.ui.settings

import ai.closepaw.llm.GgufModel
import ai.closepaw.llm.GgufRuntime
import ai.closepaw.llm.GgufVariant
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.util.Locale

internal enum class LocalFilter(val label: String) {
    ALL("All"), INSTALLED("On device"), AVAILABLE("Available")
}

internal fun formatModelSize(bytes: Long): String =
    if (bytes >= 1_000_000_000) String.format(Locale.ROOT, "%.2f GB", bytes / 1e9)
    else String.format(Locale.ROOT, "%.1f MB", bytes / 1e6)

internal fun List<GgufModel>.availableModels(files: List<String>, query: String): Map<String, List<GgufModel>> {
    val term = query.trim()
    return mapNotNull { model ->
        val matches = model.name.contains(term, true) || model.repo.contains(term, true)
        val choices = model.variants.filter {
            it.localName !in files && (matches || it.file.contains(term, true))
        }
        if (choices.isEmpty()) null else model.copy(variants = choices)
    }.groupBy { it.family }.toSortedMap()
}

internal fun List<GgufModel>.modelFor(file: String) = firstOrNull { model ->
    model.variants.any { it.localName == file }
}

private const val READY = "Ready to use"

@Composable
internal fun LocalModelPicker(
    library: GgufLibraryViewModel,
    selected: String?,
    saved: String?,
    onSelect: (String) -> Unit,
    onRemove: (String) -> Unit,
    runtime: GgufRuntime.State,
    canChange: (String) -> Boolean,
    onLoad: (String) -> Unit,
    onUnload: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val files = library.files
    val catalog = library.catalog
    var filter by rememberSaveable { mutableStateOf(LocalFilter.ALL) }
    var query by rememberSaveable { mutableStateOf("") }
    var expanded by remember(query, catalog) {
        val families = catalog.map { it.family }.distinct().sorted()
        val initial = if (query.isNotBlank()) families else if (files.isEmpty()) families.take(1) else emptyList()
        mutableStateOf(initial.toSet() + READY)
    }
    var dialog by remember { mutableStateOf<GgufModel?>(null) }
    val list = rememberLazyListState()
    val transfer = library.transfer
    val loaded = runtime as? GgufRuntime.State.Loaded
    val loading = runtime as? GgufRuntime.State.Loading
    val installed = remember(files, catalog, query, filter, selected) {
        if (filter == LocalFilter.AVAILABLE) emptyList() else files.filter {
            it.substringAfter('_').contains(query.trim(), true) ||
                catalog.modelFor(it)?.name?.contains(query.trim(), true) == true
        }.sortedByDescending { it == selected }
    }
    val groups = remember(catalog, files, query, filter) {
        if (filter == LocalFilter.INSTALLED) emptyMap() else catalog.availableModels(files, query)
    }
    // Keep Cancel inside the list even when search, a filter or a collapsed
    // family hides the original download row.
    val inline = transfer != null && groups.any { (family, models) ->
        family in expanded && models.any { it.repo == transfer.repo }
    }
    LaunchedEffect(query, filter, files, inline) {
        if (transfer == null || !inline) list.scrollToItem(0)
    }
    LaunchedEffect(library.justAdded) {
        library.justAdded?.let {
            query = ""
            filter = LocalFilter.INSTALLED
            expanded = expanded + READY
            onSelect(it)
            library.acknowledgeAddition()
        }
    }
    SettingsSection(title = "Library") {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            LocalFilter.entries.forEachIndexed { index, option ->
                SegmentedButton(
                    selected = filter == option,
                    onClick = {
                        filter = option
                        expanded = expanded + READY
                    },
                    shape = SegmentedButtonDefaults.itemShape(index, LocalFilter.entries.size),
                    icon = {},
                ) { Text(option.label) }
            }
        }
    }
    Spacer(Modifier.height(20.dp))
    SettingsSection(title = "Local Model") {
        ModelPickerFrame(
            query, { query = it }, installed.isEmpty() && groups.isEmpty() && transfer == null,
            when {
                !library.ready -> "Opening library…"
                filter == LocalFilter.INSTALLED -> "Download or import a model to see it here."
                else -> "No more models to download."
            },
        ) {
            LazyColumn(state = list, modifier = Modifier.fillMaxWidth()) {
                fun header(label: String, size: Int): Boolean {
                    val open = label in expanded
                    item(key = label) {
                        GroupHeaderRow(label, size, open) {
                            expanded = if (open) expanded - label else expanded + label
                        }
                    }
                    return open
                }
                if (transfer != null && !inline) {
                    item(key = "active-transfer") { TransferRow(transfer, library::cancel) }
                }
                if (installed.isNotEmpty() && header(READY, installed.size)) {
                    items(installed, key = { it }) { file ->
                        val model = catalog.modelFor(file)
                        val variant = model?.variants?.first { it.localName == file }
                        val label = model?.name ?: file.substringAfter('_').removeSuffix(".gguf")
                        val resident = loaded?.config?.file == file
                        val opening = loading?.config?.file == file
                        val info = variant?.let { "${it.quantization} · ${formatModelSize(it.bytes)}" } ?: "Imported"
                        PickerRow(
                            label = label,
                            selected = selected == file,
                            detail = when {
                                opening -> "Loading…"
                                resident && loaded?.generating == true -> "Generating · $info"
                                resident -> "Loaded · $info"
                                else -> info
                            },
                            onClick = {
                                focus.clearFocus()
                                onSelect(file)
                            },
                        ) {
                            if (opening || (runtime == GgufRuntime.State.Unloading && file == saved)) {
                                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                            } else {
                                TextButton(
                                    enabled = canChange(file),
                                    onClick = {
                                        focus.clearFocus()
                                        if (resident) onUnload() else onLoad(file)
                                    },
                                ) { Text(if (resident) "Unload" else "Load") }
                            }
                            if (saved != file && !resident && !opening) {
                                IconButton(onClick = { onRemove(file) }, enabled = !library.changingModel) {
                                    Icon(Icons.Outlined.Delete, "Remove $label", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                groups.forEach { (family, models) ->
                    if (header(family, models.size)) {
                        items(models, key = { it.repo }) { model ->
                            if (transfer?.repo == model.repo) {
                                TransferRow(transfer, library::cancel)
                                return@items
                            }
                            val variants = model.variants
                            val size = formatModelSize(variants.minOf { it.bytes })
                            val detail = if (variants.size == 1) "${variants.first().quantization} · $size"
                                else "${variants.size} sizes · from $size"
                            PickerRow(
                                label = model.name,
                                selected = null,
                                detail = detail,
                                onClick = {
                                    focus.clearFocus()
                                    dialog = model
                                },
                            ) {
                                Icon(Icons.Outlined.Download, "Download ${model.name}", tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }
    }
    dialog?.let { model ->
        DownloadDialog(model, library.transfer != null, onDismiss = { dialog = null }) {
            dialog = null
            library.download(model, it)
        }
    }
}

@Composable
internal fun TransferRow(transfer: GgufLibraryViewModel.Transfer, onCancel: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(transfer.label, style = MaterialTheme.typography.bodyMedium)
            val total = transfer.total
            val size = formatModelSize(transfer.bytes)
            if (total == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(size, style = MaterialTheme.typography.bodySmall)
            } else {
                val fraction = transfer.bytes.toFloat() / total
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                Text(
                    "$size of ${formatModelSize(total)} · ${transfer.bytes * 100 / total}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        TextButton(onClick = onCancel) { Text("Cancel") }
    }
}

@Composable
private fun DownloadDialog(
    model: GgufModel,
    busy: Boolean,
    onDismiss: () -> Unit,
    onDownload: (GgufVariant) -> Unit,
) {
    var selected by remember(model) { mutableStateOf(model.variants.first()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(model.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Hugging Face · ${model.repo}", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(16.dp))
                Text("Quantization", style = MaterialTheme.typography.titleSmall)
                Text("Smaller files use less storage and memory.", style = MaterialTheme.typography.bodySmall)
                Column(Modifier.selectableGroup()) {
                    model.variants.forEach { variant ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .selectable(selected == variant, role = Role.RadioButton, onClick = { selected = variant }),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected == variant, onClick = null)
                            Spacer(Modifier.width(12.dp))
                            Text(variant.quantization, Modifier.weight(1f))
                            Text(formatModelSize(variant.bytes))
                        }
                    }
                }
                if (busy) Text("Finish or cancel the current transfer first.")
            }
        },
        confirmButton = {
            TextButton(onClick = { onDownload(selected) }, enabled = !busy) { Text("Download") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
