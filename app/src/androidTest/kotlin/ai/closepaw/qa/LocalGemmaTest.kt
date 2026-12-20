package ai.closepaw.qa

import ai.closepaw.llm.GgufClient
import ai.closepaw.llm.GgufConfig
import ai.closepaw.llm.GgufRuntime
import ai.closepaw.ui.settings.LocalTabContent
import ai.closepaw.ui.theme.ClosePawTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openai.core.JsonValue
import com.openai.models.responses.EasyInputMessage
import com.openai.models.responses.FunctionTool
import com.openai.models.responses.ResponseInputItem
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Optional on-device regression using the Gemma 3 1B Q4_K_M fixture in doc/local-gguf.md. */
@RunWith(AndroidJUnit4::class)
class LocalGemmaTest {
    @get:Rule val compose = createComposeRule()

    @Test fun loadChatUnloadAndReload() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(app.noBackupFilesDir, "gguf/test_gemma.gguf")
        assumeTrue(file.isFile)
        val config = GgufConfig(file.name, context = 2048, output = 48, temperature = 0f, threads = 2)
        val runtime = GgufRuntime.shared
        val client = GgufClient(config)
        compose.setContent {
            ClosePawTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalTabContent(config, true, { assertEquals(config, it.gguf) })
                }
            }
        }
        fun tap(label: String) {
            compose.waitUntil(60_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithText(label)[0].performClick()
        }
        fun user(text: String) = ResponseInputItem.ofEasyInputMessage(
            EasyInputMessage.builder().role(EasyInputMessage.Role.USER).content(text).build()
        )
        try {
            compose.onNodeWithText("On device").performClick()
            tap("Load")
            compose.waitUntil(60_000) { client.isReady() || runtime.state.value is GgufRuntime.State.Failed }
            assertTrue(runtime.state.value.toString(), client.isReady())
            val reply = runBlocking {
                client.chatWithTools(
                    "Answer briefly.",
                    listOf(user("hey"), user("What is the capital of France?")),
                    listOf(FunctionTool.builder().name("weather").description("Get weather").strict(false)
                        .parameters(FunctionTool.Parameters.builder().putAdditionalProperty("type", JsonValue.from("object")).build())
                        .build()),
                )
            }
            assertTrue(reply.textContent.orEmpty(), reply.textContent.orEmpty().contains("Paris"))
            tap("Unload")
            compose.waitUntil(30_000) { runtime.state.value == GgufRuntime.State.Unloaded }
            assertTrue(file.isFile)
            tap("Load")
            compose.waitUntil(60_000) { client.isReady() }
            tap("Unload")
            compose.waitUntil(30_000) { runtime.state.value == GgufRuntime.State.Unloaded }
        } finally {
            runBlocking { runtime.unload(config) }
        }
    }
}
