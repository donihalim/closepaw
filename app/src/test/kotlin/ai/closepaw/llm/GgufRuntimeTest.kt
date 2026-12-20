package ai.closepaw.llm

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GgufRuntimeTest {
    @get:Rule val folder = TemporaryFolder()
    private val config = GgufConfig("test.gguf")

    @Test fun sessionsShareOneEngineAndCannotResurrectAnUnloadedModel() = runBlocking {
        val file = folder.newFile(config.file)
        val events = mutableListOf<String>()
        val runtime = GgufRuntime(open = { events.add("open"); 17L }, close = { events.add("close $it") })
        val first = GgufClient(config, runtime)
        val second = GgufClient(config, runtime)
        assertThat(first.isReady()).isFalse()
        runtime.load(folder.root, config)
        runtime.load(folder.root, config)
        assertThat(first.isReady()).isTrue()
        assertThat(second.isReady()).isTrue()
        first.cleanup()
        assertThat(first.isReady()).isFalse()
        assertThat(second.isReady()).isTrue()
        runtime.unload(config)
        runtime.unload(config)
        assertThat(second.isReady()).isFalse()
        assertThat(runCatching { runtime.withModel(config) { it } }.isFailure).isTrue()
        assertThat(events).containsExactly("open", "close 17").inOrder()
        assertThat(file.isFile).isTrue()
        runtime.load(folder.root, config)
        assertThat(second.isReady()).isTrue()
        runtime.unload(config)
    }

    @Test fun switchingClosesOldEngineBeforeOpeningAndRejectsStaleRequests() = runBlocking {
        folder.newFile(config.file)
        val other = config.copy(context = 4096, temperature = 0.6f)
        val events = mutableListOf<String>()
        val runtime = GgufRuntime(open = { events.add("open"); events.size.toLong() }, close = { events.add("close $it") })
        runtime.load(folder.root, config)
        runtime.load(folder.root, other)
        runtime.unload(config)
        assertThat(events).containsExactly("open", "close 1", "open").inOrder()
        assertThat(runCatching { runtime.withModel(config) { it } }.isFailure).isTrue()
        assertThat(runtime.withModel(other) { it }).isEqualTo(3L)
        runtime.unload(other)
    }

    @Test fun cancellationReleasesTurnBeforeUnloadCanFreeHandle() = runBlocking {
        folder.newFile(config.file)
        val closed = mutableListOf<Long>()
        val runtime = GgufRuntime(open = { 31L }, close = { closed.add(it) })
        runtime.load(folder.root, config)
        val wait = CompletableDeferred<Unit>()
        val turn = launch(start = CoroutineStart.UNDISPATCHED) { runtime.withModel(config) { wait.await() } }
        assertThat(runtime.state.value).isEqualTo(GgufRuntime.State.Loaded(config, generating = true))
        val unload = launch(start = CoroutineStart.UNDISPATCHED) { runtime.unload(config) }
        assertThat(closed).isEmpty()
        turn.cancelAndJoin()
        unload.join()
        assertThat(closed).containsExactly(31L)
        assertThat(runtime.state.value).isEqualTo(GgufRuntime.State.Unloaded)
    }

    @Test fun failedLoadCanBeRetriedWithoutLeakingAHandle() = runBlocking {
        val runtime = GgufRuntime(open = { 12L }, close = {})
        assertThat(runCatching { runtime.load(folder.root, config) }.isFailure).isTrue()
        assertThat(runtime.state.value).isInstanceOf(GgufRuntime.State.Failed::class.java)
        folder.newFile(config.file)
        runtime.load(folder.root, config)
        assertThat(runtime.isLoaded(config)).isTrue()
        runtime.unload(config)
    }
}
