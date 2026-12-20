package ai.closepaw.llm

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

internal class GgufFiles(
    private val directory: File,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followSslRedirects(false)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
) {
    // Called once when the activity's library is created, before starting any transfers.
    suspend fun clearInterruptedCopies() = withContext(Dispatchers.IO) {
        directory.listFiles().orEmpty().filter { it.name.endsWith(".part") }.forEach { it.delete() }
    }

    suspend fun download(model: GgufModel, variant: GgufVariant, progress: (Long) -> Unit): String =
        withContext(Dispatchers.IO) {
            directory.mkdirs()
            check(!File(directory, variant.localName).exists()) { "This file is already on your device." }
            check(directory.usableSpace >= variant.bytes) { "Free up storage and try again." }
            val call = client.newCall(Request.Builder().url(model.url(variant)).build())
            coroutineScope {
                // Interrupt a blocking socket read as soon as the user cancels.
                val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { call.cancel() }
                }
                try {
                    call.execute().use { response ->
                        check(response.code == 200) { "Download failed (HTTP ${response.code}). Try again." }
                        val body = checkNotNull(response.body)
                        val length = body.contentLength()
                        check(length == -1L || length == variant.bytes) { "Unexpected download size." }
                        copy(body.byteStream(), variant.file, variant, progress)
                    }
                } catch (e: IOException) {
                    // OkHttp reports a closed socket for a cancelled blocking read.
                    currentCoroutineContext().ensureActive()
                    throw e
                } finally {
                    cancellation.cancel()
                }
            }
        }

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
            stream.use { copy(it, name, progress = progress) }
        }

    internal suspend fun copy(
        source: InputStream,
        name: String,
        expected: GgufVariant? = null,
        progress: (Long) -> Unit,
    ): String {
        directory.mkdirs()
        val safe = name.substringBeforeLast('.').replace(Regex("[^a-zA-Z0-9._-]"), "-").take(120)
        val digest = expected?.let { MessageDigest.getInstance("SHA-256") }
        val dest = File(directory, expected?.localName ?: "model${UUID.randomUUID()}_$safe.gguf")
        val tmp = File.createTempFile("import", ".part", directory)
        try {
            val input = DataInputStream(source.buffered(128 * 1024))
            val header = ByteArray(24)
            input.readFully(header)
            require(header.decodeToString(0, 4) == "GGUF" && header[4].toInt() in 2..3 &&
                header.sliceArray(5..7).all { it == 0.toByte() }) { "Choose a GGUF v2 or v3 file." }
            tmp.outputStream().buffered(128 * 1024).use { output ->
                output.write(header)
                digest?.update(header)
                val buffer = ByteArray(1024 * 1024)
                var copied = header.size.toLong()
                var lastProgress = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    copied += count
                    check(expected == null || copied <= expected.bytes) { "Download exceeds expected size." }
                    output.write(buffer, 0, count)
                    digest?.update(buffer, 0, count)
                    if (copied - lastProgress >= buffer.size || copied == expected?.bytes) {
                        progress(copied)
                        lastProgress = copied
                    }
                }
                require(copied > header.size) { "Incomplete GGUF file" }
                if (expected != null) {
                    val hash = checkNotNull(digest).digest().joinToString("") { "%02x".format(it) }
                    check(copied == expected.bytes && hash == expected.sha256) {
                        "The downloaded file failed verification. Please retry."
                    }
                }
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
