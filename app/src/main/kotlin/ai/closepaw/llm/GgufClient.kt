package ai.closepaw.llm

import com.openai.models.responses.EasyInputMessage
import com.openai.models.responses.FunctionTool
import com.openai.models.responses.ResponseInputItem
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal object GgufNative {
    init { System.loadLibrary("closepaw_gguf") }
    external fun open(config: ByteArray): Long
    external fun start(handle: Long, request: ByteArray)
    external fun step(handle: Long): ByteArray?
    external fun close(handle: Long)
}

internal class GgufClient(
    private val directory: File,
    private val config: GgufConfig,
) : LLMClient() {
    private val lock = Mutex()
    @Volatile private var handle = 0L
    private var closed = false

    private fun loadLocked() {
        check(!closed) { "Local session closed" }
        if (handle == 0L) handle = GgufNative.open(config.nativeOptions(directory))
    }

    suspend fun loadModel() = withContext(Dispatchers.IO) { lock.withLock { loadLocked() } }

    override fun isReady() = handle != 0L

    override suspend fun cleanup() = withContext(NonCancellable + Dispatchers.IO) {
        lock.withLock {
            if (handle != 0L) GgufNative.close(handle)
            handle = 0L
            closed = true
        }
    }

    override suspend fun chatWithTools(
        systemPrompt: String, inputItems: List<ResponseInputItem>, tools: List<FunctionTool>,
        model: String, maxOutputTokens: Long?,
    ): ResponsesResult = withContext(Dispatchers.IO) {
        generate(systemPrompt, inputItems, tools, maxOutputTokens, UUID.randomUUID().toString()) {}
    }

    override fun chatWithToolsStreaming(
        systemPrompt: String, inputItems: List<ResponseInputItem>, tools: List<FunctionTool>, model: String,
    ): Flow<LLMStreamEvent> = flow {
        val id = UUID.randomUUID().toString()
        emit(LLMStreamEvent.Created(id))
        val result = generate(systemPrompt, inputItems, tools, null, id) {
            emit(LLMStreamEvent.TextDelta(it))
        }
        result.toolCalls.forEach { emit(LLMStreamEvent.ToolCallDone(it)) }
        emit(LLMStreamEvent.Completed)
    }.flowOn(Dispatchers.IO)

    private suspend fun generate(
        system: String, items: List<ResponseInputItem>, tools: List<FunctionTool>,
        maxOutput: Long?, id: String, delta: suspend (String) -> Unit,
    ): ResponsesResult = lock.withLock {
        loadLocked() // Resumed sessions don't go through the activity's loading indicator.
        val limit = (maxOutput ?: config.output.toLong()).coerceIn(1L, config.output.toLong()).toInt()
        val request = GgufChat.request(system, items, tools, limit)
        try {
            GgufNative.start(handle, request.toString().encodeToByteArray())
        } catch (overflow: IndexOutOfBoundsException) {
            throw ContextWindowExceededException(overflow.message.orEmpty(), overflow)
        }
        var sent = ""
        var final: JSONObject
        while (true) {
            currentCoroutineContext().ensureActive()
            val bytes = GgufNative.step(handle) ?: continue
            val message = JSONObject(bytes.decodeToString())
            val partial = message.has("partial")
            val text = if (partial) message.getString("partial").trimEnd('\uFFFD') else message.getString("content")
            if (text.startsWith(sent) && text.length > sent.length) {
                delta(text.substring(sent.length))
                sent = text
            }
            if (!partial) {
                final = message
                break
            }
        }
        currentCoroutineContext().ensureActive()
        GgufChat.result(final, tools.map { it.name() }.toSet(), id)
    }
}

internal object GgufChat {
    fun request(system: String, items: List<ResponseInputItem>, tools: List<FunctionTool>, limit: Int): JSONObject {
        val messages = JSONArray()
        fun message(role: String, text: String) = JSONObject().put("role", role).put("content", text)
        if (system.isNotBlank()) messages.put(message("system", system))
        val names = mutableMapOf<String, String>()
        for (item in items) {
            when {
                item.isEasyInputMessage() -> {
                    val msg = item.asEasyInputMessage()
                    val role = when (msg.role()) {
                        EasyInputMessage.Role.ASSISTANT -> "assistant"
                        EasyInputMessage.Role.SYSTEM, EasyInputMessage.Role.DEVELOPER -> "system"
                        else -> "user"
                    }
                    messages.put(message(role, ChatCompletionInterop.extractStringContent(msg.content())))
                }
                item.isFunctionCall() -> {
                    val call = item.asFunctionCall()
                    names[call.callId()] = call.name()
                    val previous = messages.optJSONObject(messages.length() - 1)
                    val assistant = previous?.takeIf { it.optString("role") == "assistant" }
                        ?: message("assistant", "").also { messages.put(it) }
                    val calls = assistant.optJSONArray("tool_calls") ?: JSONArray().also { assistant.put("tool_calls", it) }
                    val function = JSONObject().put("name", call.name()).put("arguments", call.arguments())
                    calls.put(JSONObject().put("type", "function").put("id", call.callId()).put("function", function))
                }
                item.isFunctionCallOutput() -> {
                    val output = item.asFunctionCallOutput()
                    val text = if (output.output().isString()) output.output().asString() else output.output().toString()
                    messages.put(message("tool", text).put("tool_call_id", output.callId()).put("name", names[output.callId()]))
                }
                else -> error("Unsupported local chat input")
            }
        }
        val schemas = JSONArray()
        tools.forEach { tool ->
            val fn = JSONObject().put("name", tool.name()).put("description", tool.description().orElse(""))
                .put("parameters", ToolParameterExtractor.extract(tool) ?: JSONObject().put("type", "object"))
            schemas.put(JSONObject().put("type", "function").put("function", fn))
        }
        return JSONObject().put("messages", messages).put("tools", schemas).put("limit", limit)
    }

    fun result(message: JSONObject, allowed: Set<String>, id: String): ResponsesResult {
        val text = message.optString("content").takeIf { it.isNotBlank() }
        val calls = message.optJSONArray("tool_calls") ?: JSONArray()
        val parsed = (0 until calls.length()).map { i ->
            val call = calls.getJSONObject(i)
            val fn = call.getJSONObject("function")
            val name = fn.getString("name")
            require(name in allowed) { "Local model requested an unavailable tool." }
            val args = kotlinx.serialization.json.Json.parseToJsonElement(fn.getString("arguments"))
            require(args is kotlinx.serialization.json.JsonObject) { "Invalid local tool arguments." }
            LLMToolCall(call.optString("id").ifBlank { "${id}_$i" }, name, args.toString())
        }
        check(text != null || parsed.isNotEmpty()) { "Empty local response. Try a larger output limit or another instruct model." }
        return ResponsesResult(text, parsed, id)
    }
}
