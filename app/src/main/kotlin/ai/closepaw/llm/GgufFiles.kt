package ai.closepaw.llm

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class GgufFiles(private val directory: File) {
    suspend fun list(): List<String> = withContext(Dispatchers.IO) {
        directory.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".gguf") }
            .sortedByDescending { it.lastModified() }.map { it.name }
    }

    suspend fun importModel(context: Context, uri: Uri, progress: (Long) -> Unit) =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "import.gguf"
            val stream = requireNotNull(resolver.openInputStream(uri)) { "Unable to read file" }
            stream.use { copy(it, name, progress) }
        }

    internal suspend fun copy(source: InputStream, name: String, progress: (Long) -> Unit): String {
        directory.mkdirs()
        val safe = name.substringBeforeLast('.').replace(Regex("[^a-zA-Z0-9._-]"), "-").take(120)
        val dest = File(directory, "model${UUID.randomUUID()}_$safe.gguf")
        val tmp = File.createTempFile("import", ".part", directory)
        try {
            val input = DataInputStream(source.buffered())
            val header = ByteArray(24)
            input.readFully(header)
            require(header.decodeToString(0, 4) == "GGUF" && header[4].toInt() in 2..3 &&
                header.sliceArray(5..7).all { it == 0.toByte() }) { "Choose a GGUF v2 or v3 file." }
            tmp.outputStream().use { output ->
                output.write(header)
                val buffer = ByteArray(1024 * 1024)
                var copied = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    copied += count
                    progress(copied)
                }
                require(copied > 0) { "Incomplete GGUF file" }
            }
            currentCoroutineContext().ensureActive()
            check(tmp.renameTo(dest)) { "Unable to save model" }
            return dest.name
        } finally {
            tmp.delete()
        }
    }

    suspend fun delete(name: String) = withContext(Dispatchers.IO) {
        require(name == File(name).name && name.endsWith(".gguf"))
        check(File(directory, name).delete()) { "Unable to remove file" }
    }
}
