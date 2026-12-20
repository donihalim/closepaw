package ai.closepaw.llm

import ai.closepaw.history.model.ConversationConfigSnapshot
import ai.closepaw.protocol.LLMBackendType
import ai.closepaw.protocol.SessionConfig
import ai.closepaw.protocol.SessionLlmConfig
import ai.closepaw.session.SessionLlmBootstrapper
import ai.closepaw.session.toConfigSnapshot
import ai.closepaw.session.toSessionConfig
import com.google.common.truth.Truth.assertThat
import com.openai.core.JsonValue
import com.openai.models.responses.EasyInputMessage
import com.openai.models.responses.FunctionTool
import com.openai.models.responses.ResponseFunctionToolCall
import com.openai.models.responses.ResponseInputItem
import java.io.File
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GgufTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun privateImportIsAtomicAndOptionsStayInsideLibrary() = runBlocking {
        val library = GgufFiles(folder.root)
        val model = "GGUF".encodeToByteArray() + byteArrayOf(3) + ByteArray(50)
        val name = library.copy(model.inputStream(), "../../tiny.gguf") {}
        val cfg = GgufConfig(name, temperature = 0f, context = 8192, topK = 19)
        val params = JSONObject(cfg.nativeOptions(folder.root).decodeToString())
        assertThat(File(params.getString("path")).parentFile).isEqualTo(folder.root)
        assertThat(params.getDouble("temperature")).isEqualTo(0.0)
        assertThat(params.getInt("context")).isEqualTo(8192)
        assertThat(params.getInt("topK")).isEqualTo(19)
        assertThat(params.getInt("batch")).isEqualTo(256)
        assertThat(runCatching { library.copy(ByteArray(80).inputStream(), "broken.gguf") {} }.isFailure).isTrue()
        assertThat(folder.root.list()!!.toList()).containsExactly(name)
        library.delete(name)
        assertThrows(IllegalArgumentException::class.java) { cfg.nativeOptions(folder.root) }
        Unit
    }

    @Test fun rejectsUnsafeParameters() {
        assertThrows(IllegalArgumentException::class.java) { GgufConfig("../bad.gguf") }
        assertThrows(IllegalArgumentException::class.java) { GgufConfig("x.gguf", threads = 0) }
        assertThrows(IllegalArgumentException::class.java) { GgufConfig("x.gguf", topP = Float.NaN) }
        assertThrows(IllegalArgumentException::class.java) { GgufConfig("x.gguf", context = 4096, output = 4096) }
    }

    @Test fun localSessionPinsAllRequestsAndPreservesSettingsThroughReload() {
        val cfg = GgufConfig("base.gguf", context = 8192, topK = 21, seed = 14, temperature = 0.62f)
        val local = LocalLLMConfig(cfg.file, "GGUF", gguf = cfg)
        val config = SessionConfig(mainModel = "glm-5", llm = SessionLlmConfig(LLMBackendType.LOCAL, local))
        val restored = Json.decodeFromString<ConversationConfigSnapshot>(
            Json.encodeToString(config.toConfigSnapshot())
        ).toSessionConfig()
        assertThat(restored.llm.localConfig).isEqualTo(local)
        val client = GgufClient(cfg)
        val session = SessionLlmBootstrapper.localSession(restored.mainModel, local, client)
        assertThat(session.modelCatalog.size).isEqualTo(1)
        val entry = session.modelCatalog.resolve("glm-5")
        assertThat(entry.supportsVision).isFalse()
        assertThat(entry.contextWindow).isEqualTo(8192)
        assertThat(session.llmClientFactory.create("glm-5")).isSameInstanceAs(client)
        assertThat(session.llmClientFactory.create("gpt-5.2")).isSameInstanceAs(client)
    }

    @Test fun messageConversionPreservesToolHistory() {
        val items = listOf(
            ResponseInputItem.ofEasyInputMessage(EasyInputMessage.builder()
                .role(EasyInputMessage.Role.ASSISTANT).content("Checking").build()),
            ResponseInputItem.ofFunctionCall(ResponseFunctionToolCall.builder()
                .callId("a").name("weather").arguments("{}").build()),
            ResponseInputItem.ofFunctionCallOutput(ResponseInputItem.FunctionCallOutput.builder()
                .callId("a").output("☀️").build()),
        )
        val request = GgufChat.request("system", items, emptyList(), 45)
        val messages = request.getJSONArray("messages")
        assertThat(messages.length()).isEqualTo(3)
        assertThat(messages.getJSONObject(1).getJSONArray("tool_calls").getJSONObject(0).getString("id")).isEqualTo("a")
        assertThat(messages.getJSONObject(2).getString("tool_call_id")).isEqualTo("a")
        assertThat(messages.getJSONObject(2).getString("content")).isEqualTo("☀️")
        assertThat(request.getInt("limit")).isEqualTo(45)
    }

    @Test fun onlyCompleteAllowedToolCallsAreReturned() {
        fun reply(args: String) = JSONObject().put("tool_calls", JSONArray().put(
            JSONObject().put("function", JSONObject().put("name", "weather").put("arguments", args))))
        val valid = GgufChat.result(reply("{}"), setOf("weather"), "id")
        assertThat(valid.toolCalls.single().callId).isEqualTo("id_0")
        assertThrows(IllegalArgumentException::class.java) { GgufChat.result(reply("{}"), emptySet(), "id") }
        assertThrows(IllegalArgumentException::class.java) { GgufChat.result(reply("{"), setOf("weather"), "id") }
        assertThrows(IllegalArgumentException::class.java) { GgufChat.result(reply("[]"), setOf("weather"), "id") }
    }

    @Test fun optionalNativeQwenSmokeTest() = runBlocking {
        val path = System.getenv("CLOSEPAW_TEST_GGUF")
        assumeTrue(!path.isNullOrBlank())
        val file = File(requireNotNull(path))
        val config = GgufConfig(file.name, temperature = 0f, context = 4096, output = 128)
        val runtime = GgufRuntime()
        val client = GgufClient(config, runtime)
        fun user(text: String) = listOf(ResponseInputItem.ofEasyInputMessage(EasyInputMessage.builder()
            .role(EasyInputMessage.Role.USER).content(text).build()))
        try {
            assertThat(client.isReady()).isFalse()
            runtime.load(file.parentFile!!, config)
            assertThat(client.isReady()).isTrue()
            val result = client.chatWithTools("Answer briefly.", user("What is the capital of France?"), emptyList())
            assertThat(result.textContent).contains("Paris")
            runtime.unload(config)
            assertThat(client.isReady()).isFalse()
            val blocked = runCatching { client.chatWithTools("", user("Hello"), emptyList()) }
            assertThat(blocked.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
            assertThat(file.isFile).isTrue()
            runtime.load(file.parentFile!!, config)
            val events = client.chatWithToolsStreaming("Answer briefly.", user("Name three colors."), emptyList()).toList()
            assertThat(events.filterIsInstance<LLMStreamEvent.TextDelta>()).isNotEmpty()
            assertThat(events.last()).isEqualTo(LLMStreamEvent.Completed)
            val weather = FunctionTool.builder().name("weather").description("Get current weather.").strict(false)
                .parameters(FunctionTool.Parameters.builder()
                    .putAdditionalProperty("type", JsonValue.from("object"))
                    .putAdditionalProperty("properties", JsonValue.from(mapOf("city" to mapOf("type" to "string"))))
                    .putAdditionalProperty("required", JsonValue.from(listOf("city")))
                    .build()).build()
            val call = client.chatWithTools("Always call a tool when available.",
                user("Get the current weather for Paris using the weather tool."), listOf(weather))
            assertThat(call.toolCalls.single().name).isEqualTo("weather")
            assertThat(JSONObject(call.toolCalls.single().arguments).getString("city")).contains("Paris")
            val failure = runCatching { client.chatWithTools("", user("test ".repeat(6000)), emptyList()) }
            assertThat(failure.exceptionOrNull()).isInstanceOf(ContextWindowExceededException::class.java)
        } finally {
            client.cleanup()
            runtime.unload(config)
        }
        assertThat(client.isReady()).isFalse()
        assertThat(runtime.state.value).isEqualTo(GgufRuntime.State.Unloaded)
    }
}
