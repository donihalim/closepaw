package ai.closepaw.llm

import com.google.common.truth.Truth.assertThat
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GgufCatalogTest {
    @get:Rule val folder = TemporaryFolder()
    private val catalog = GgufModel.parse(File("src/main/assets/gguf-catalog.json").readText())
    private val data = "GGUF".encodeToByteArray() + byteArrayOf(3) + ByteArray(60)
    private val variant = GgufVariant("tiny-Q4_K_M.gguf", data.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) })
    private val model = catalog.first().copy(variants = listOf(variant))

    @Test fun bundledModelsHaveUniqueFilesAndPinnedUrls() {
        assertThat(catalog.map { it.name }).containsAtLeast(
            "Gemma 3 1B", "SmolLM3 3B", "Qwen3.5 4B", "Qwen3.5 2B", "LFM2.5 2.6B", "LFM3 1.7B")
        val variants = catalog.flatMap { it.variants }
        assertThat(variants.map { it.localName }).containsNoDuplicates()
        assertThat(variants.maxOf { it.bytes }).isGreaterThan(Int.MAX_VALUE.toLong())
        catalog.forEach { entry ->
            entry.variants.forEach {
                assertThat(entry.url(it)).isEqualTo("https://huggingface.co/${entry.repo}/resolve/${entry.revision}/${it.file}")
                assertThat(GgufConfig(it.localName).displayName).isEqualTo(it.file)
                assertThat(it.quantization).isIn(listOf("Q4_K_M", "Q5_K_M", "Q8_0"))
            }
        }
        assertThat(runCatching { variant.copy(file = "../bad.gguf") }.isFailure).isTrue()
        assertThat(runCatching { model.copy(revision = "main") }.isFailure).isTrue()
    }

    private fun library(server: MockWebServer): GgufFiles {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
        }.build()
        return GgufFiles(folder.root, client)
    }

    @Test fun rejectsHttpErrorsTruncationAndCorruptionThenRetries() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val files = library(server)
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setBody(Buffer().write(data.copyOf(30))))
            server.enqueue(MockResponse().setBody(Buffer().write(data.clone().apply { this[lastIndex] = 1 })))
            server.enqueue(MockResponse().setBody(Buffer().write(data)))
            repeat(3) {
                assertThat(runCatching { files.download(model, variant) {} }.isFailure).isTrue()
                assertThat(folder.root.list()!!).isEmpty()
            }
            var progress = 0L
            val name = files.download(model, variant) { progress = it }
            assertThat(progress).isEqualTo(variant.bytes)
            assertThat(files.list()).containsExactly(variant.localName)
            assertThat(File(folder.root, name).readBytes()).isEqualTo(data)
            assertThat(runCatching { files.download(model, variant) {} }.isFailure).isTrue()
            assertThat(server.requestCount).isEqualTo(4)
        }
    }

    @Test fun cancelInterruptsBlockedReadAndCleansPartialFile() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val files = library(server)
            server.enqueue(MockResponse().setBody(Buffer().write(data)).throttleBody(32, 5, TimeUnit.SECONDS))
            val task = launch(Dispatchers.IO) { files.download(model, variant) {} }
            checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(3000) { task.cancelAndJoin() }
            assertThat(folder.root.list()!!).isEmpty()
        }
    }

    @Test fun optionalLiveCatalogDownload() = runBlocking {
        assumeTrue(System.getenv("CLOSEPAW_TEST_DOWNLOAD") == "1")
        val files = GgufFiles(folder.root)
        val entry = catalog.first { it.name == "LFM2 350M" }
        val file = entry.variants.first()
        val name = files.download(entry, file) {}
        assertThat(File(folder.root, name).length()).isEqualTo(file.bytes)
    }
}
