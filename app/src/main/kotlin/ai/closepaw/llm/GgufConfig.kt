package ai.closepaw.llm

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject

/** Filenames are relative to the private model directory, including in checkpoints. */
@Serializable
data class GgufConfig(
    val file: String,
    val context: Int = 16384,
    val threads: Int = 4,
    val batch: Int = 256,
    val output: Int = 1024,
    val temperature: Float = 0.3f,
    val topK: Int = 40,
    val topP: Float = 0.95f,
    val minP: Float = 0.05f,
    val repeat: Float = 1.05f,
    val frequency: Float = 0f,
    val presence: Float = 0f,
    val seed: Int = -1,
) {
    init {
        require(file == File(file).name && file.endsWith(".gguf", true) && '\u0000' !in file)
        require(context in 2048..65536 && threads in 1..32 && batch in 32..1024)
        require(output in 1..context / 2 && temperature in 0f..2f)
        require(topK in 0..200 && topP in 0.01f..1f && minP in 0f..1f)
        require(repeat in 0.5f..2f && frequency in -2f..2f && presence in -2f..2f)
        require(seed >= -1)
    }

    val displayName get() = file.substringAfter('_')

    fun nativeOptions(directory: File): ByteArray {
        fun path(name: String): String {
            val source = File(directory, name)
            require(source.isFile && source.canonicalFile.parentFile == directory.canonicalFile) {
                "GGUF file missing. Import it again in Local settings and start a new session."
            }
            return source.absolutePath
        }
        val json = Json { encodeDefaults = true }
        return JSONObject(json.encodeToString(this))
            .put("path", path(file))
            .toString().encodeToByteArray()
    }
}
