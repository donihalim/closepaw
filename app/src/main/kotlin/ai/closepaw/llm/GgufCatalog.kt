package ai.closepaw.llm

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Only bundled, revision-pinned single-file models are eligible for network installation. */
@Serializable
internal data class GgufModel(
    val name: String,
    val family: String,
    val repo: String,
    val revision: String,
    val context: Int,
    val variants: List<GgufVariant>,
) {
    init {
        require(repo.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]*/[A-Za-z0-9_-][A-Za-z0-9_.-]*")))
        require(revision.matches(Regex("[0-9a-f]{40}")))
        require(context >= 2048 && variants.isNotEmpty())
    }

    fun url(variant: GgufVariant): String {
        require(variant in variants)
        return "https://huggingface.co/$repo/resolve/$revision/${variant.file}"
    }

    companion object {
        fun parse(json: String) = Json.decodeFromString<List<GgufModel>>(json)
    }
}

@Serializable
internal data class GgufVariant(val file: String, val bytes: Long, val sha256: String) {
    init {
        require(file.matches(Regex("[A-Za-z0-9_.-]{1,150}\\.gguf")))
        require(bytes > 24 && sha256.matches(Regex("[0-9a-f]{64}")))
    }

    val quantization get() = file.removeSuffix(".gguf").substringAfterLast('-').uppercase()
    val localName get() = "${sha256}_$file"
}
