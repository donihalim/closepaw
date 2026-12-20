package ai.closepaw.ui.settings

import ai.closepaw.llm.GgufModel
import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Test

class LocalModelPickerTest {
    private val catalog = GgufModel.parse(File("src/main/assets/gguf-catalog.json").readText())

    @Test fun searchFindsFamiliesModelNamesAndQuantizations() {
        val groups = catalog.availableModels(emptyList(), "")
        assertThat(groups.keys).containsExactly("Gemma", "LFM", "Llama", "Qwen", "SmolLM").inOrder()
        val matches = catalog.availableModels(emptyList(), " qWen3.5 2B ").values.flatten()
        assertThat(matches.single().name).isEqualTo("Qwen3.5 2B")
        val quantized = catalog.availableModels(emptyList(), "q5_k_m").values.flatten()
        assertThat(quantized.flatMap { it.variants }.map { it.quantization }.distinct()).containsExactly("Q5_K_M")
        assertThat(catalog.availableModels(emptyList(), "unknown-model")).isEmpty()
    }

    @Test fun installedVariantsAreRemovedIndividually() {
        val model = catalog.first()
        val files = model.variants.map { it.localName }
        assertThat(catalog.modelFor(files.first())).isEqualTo(model)
        assertThat(catalog.modelFor("import_custom.gguf")).isNull()
        val remaining = catalog.availableModels(files.take(1), model.name).values.flatten().single()
        assertThat(remaining.variants).isEqualTo(model.variants.drop(1))
        assertThat(catalog.availableModels(files, model.name)).isEmpty()
        assertThat(formatModelSize(2_712_600_000L)).isEqualTo("2.71 GB")
    }
}
