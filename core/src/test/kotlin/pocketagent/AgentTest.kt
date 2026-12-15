package pocketagent

import java.io.File
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import pocketagent.agent.*
import pocketagent.llm.*
import pocketagent.plugins.*
import pocketagent.tools.*

private class Scripted(private val replies: List<List<Block>>) : Provider {
    override val config = ProviderConfig("t", "t", ProviderKind.OpenAiCompatible, "http://x", "m")
    val seen = ArrayList<Request>()
    override fun stream(request: Request) = flow {
        seen += request
        val b = replies[seen.size - 1]
        emit(StreamEvent.Done(Message(Role.Assistant, b), if (b.any { it is Block.ToolUse }) Stop.ToolUse else Stop.EndTurn, Usage(10, 5)))
    }
    override suspend fun models() = listOf("m")
}

class AgentTest {
    private val dir: File = Files.createTempDirectory("ws").toFile().canonicalFile
    private val ctx = ToolContext(dir, LocalShell("/bin/sh"))
    private val write = Block.ToolUse("1", "write", buildJsonObject { put("path", "a.txt"); put("content", "hi") })
    private fun agent(p: Provider, hooks: Hooks = Hooks(emptyList()), answer: Answer) =
        Agent(p, listOf(ReadTool, WriteTool), ctx, "sys", { Mode.Ask }, { emptyList() }, { answer }, {}, { m, _ -> saved = m }, hooks)
    private var saved: List<Message> = emptyList()
    private fun go(a: Agent) = runBlocking { a.run(emptyList(), Message.user("go")).toList() }
    @AfterTest fun clean() { dir.deleteRecursively() }

    @Test fun runsAToolAndReturnsItsResult() {
        val p = Scripted(listOf(listOf(write), listOf(Block.Text("done"))))
        val events = go(agent(p, answer = Answer.Once))
        assertEquals("hi", File(dir, "a.txt").readText())
        assertIs<Block.ToolResult>(p.seen[1].messages.last().blocks.single())
        assertIs<AgentEvent.Finished>(events.last())
    }

    @Test fun stoppingInTheMiddleKeepsAValidHistory() = runBlocking {
        val slow = object : Tool {
            override val spec = toolSpec("slow", "waits")
            override fun risk(input: JsonObject, ctx: ToolContext) = Risk.Read
            override fun title(input: JsonObject) = "slow"
            override suspend fun run(input: JsonObject, ctx: ToolContext): ToolOutput { delay(60_000); return ToolOutput("late") }
        }
        val calls = listOf(Block.ToolUse("1", "slow", JsonObject(emptyMap())), Block.ToolUse("2", "slow", JsonObject(emptyMap())))
        val a = Agent(Scripted(listOf(calls)), listOf(slow), ctx, "sys", { Mode.Ask }, { emptyList() }, { Answer.Once }, {}, { m, _ -> saved = m })
        val job = launch(Dispatchers.Default) { a.run(emptyList(), Message.user("go")).collect {} }
        delay(500); job.cancelAndJoin()
        assertEquals(3, saved.size)
        assertEquals(listOf("1", "2"), saved.last().blocks.map { (it as Block.ToolResult).id })
    }

    @Test fun theSameCallOverAndOverIsStopped() {
        File(dir, "a.txt").writeText("same")
        val read = Block.ToolUse("r", "read", buildJsonObject { put("path", "a.txt") })
        val p = Scripted(List(10) { listOf(read) })
        val events = go(agent(p, answer = Answer.Once))
        val failed = assertIs<AgentEvent.Failed>(events.last())
        assertContains(failed.message, "same tool call")
        assertEquals(4, p.seen.size)
        // From the first repeat on, the model is told it is going round in circles.
        assertContains((p.seen[2].messages.last().blocks.single() as Block.ToolResult).content, "same call and the same result")
        assertIs<Block.ToolResult>(saved.last().blocks.single())
    }

    @Test fun aRepeatedCallWithANewResultIsNotALoop() {
        val read = Block.ToolUse("r", "read", buildJsonObject { put("path", "a.txt") })
        var n = 0
        val p = object : Provider {
            override val config = ProviderConfig("t", "t", ProviderKind.OpenAiCompatible, "http://x", "m")
            override fun stream(request: Request) = flow {
                n++
                File(dir, "a.txt").writeText("version $n")
                val b = if (n < 6) listOf(read) else listOf(Block.Text("done"))
                emit(StreamEvent.Done(Message(Role.Assistant, b), if (n < 6) Stop.ToolUse else Stop.EndTurn, Usage()))
            }
            override suspend fun models() = listOf("m")
        }
        assertIs<AgentEvent.Finished>(go(agent(p, answer = Answer.Once)).last())
    }

    @Test fun repeatingTextIsCutOff() {
        val p = object : Provider {
            override val config = ProviderConfig("t", "t", ProviderKind.OpenAiCompatible, "http://x", "m")
            override fun stream(request: Request) = flow {
                emit(StreamEvent.Text("Here is the plan. "))
                repeat(500) { emit(StreamEvent.Text("I will check the file and then I will check the file again to be sure. ")) }
                emit(StreamEvent.Done(Message(Role.Assistant, listOf(Block.Text("never"))), Stop.EndTurn, Usage()))
            }
            override suspend fun models() = listOf("m")
        }
        val events = go(agent(p, answer = Answer.Once))
        assertContains(assertIs<AgentEvent.Failed>(events.last()).message, "repeating")
        assertTrue(events.count { it is AgentEvent.Text } < 30)
        assertContains(saved.last().text, "repeating itself")
    }

    @Test fun ordinaryTextIsNotALoop() {
        val w = LoopWatch()
        val code = (1..200).joinToString("\n") { "    val x$it = compute($it) // ${"=".repeat(90)}" }
        assertFalse(code.chunked(7).any { w.add(it) })
    }

    @Test fun aNoReachesTheModelAndNothingIsWritten() {
        val p = Scripted(listOf(listOf(write), listOf(Block.Text("ok"))))
        go(agent(p, answer = Answer.No("wrong file")))
        assertFalse(File(dir, "a.txt").exists())
        val r = p.seen[1].messages.last().blocks.single() as Block.ToolResult
        assertTrue(r.isError && "wrong file" in r.content)
    }

    @Test fun aFailingHookBlocksTheCall() {
        val p = Scripted(listOf(listOf(write), listOf(Block.Text("ok"))))
        go(agent(p, Hooks(listOf(Hook(HookEvent.BeforeTool, "write", "echo nope from \$PLUGIN_DIR; exit 1") to dir)), Answer.Once))
        assertFalse(File(dir, "a.txt").exists())
        assertTrue("nope from $dir" in (p.seen[1].messages.last().blocks.single() as Block.ToolResult).content)
    }

    @Test fun pluginArgumentsCannotBecomeCommands() = runBlocking {
        val d = File(dir, "p").apply { mkdirs() }
        File(d, "plugin.json").writeText("""{"name":"demo","tools":[{"name":"say","description":"d","run":"printf %s \"${'$'}ARG_text\"","parameters":{"type":"object"}}]}""")
        val plugin = loadPlugin(d)
        val out = PluginTool(plugin, plugin.manifest.tools.single()).run(buildJsonObject { put("text", "'; touch hacked; '\$(touch hacked)") }, ctx)
        assertEquals("'; touch hacked; '\$(touch hacked)", out.text)
        assertFalse(File(dir, "hacked").exists())
    }

    private fun serve(body: String, use: suspend (String) -> Unit) {
        MockWebServer().use { s ->
            s.enqueue(MockResponse.Builder().addHeader("Content-Type", "text/event-stream").body(body).build())
            s.start(); runBlocking { use(s.url("/v1").toString()) }
        }
    }

    @Test fun readsOpenAiStreamsWithSplitToolArguments() = serve(
        """
        data: {"choices":[{"delta":{"content":"Hi"}}]}

        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"read","arguments":"{\"pa"}}]}}]}

        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"th\":\"x\"}"}}]},"finish_reason":"tool_calls"}]}

        data: {"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":3}}

        data: [DONE]

        """.trimIndent()
    ) { url ->
        val done = OpenAiProvider(ProviderConfig("o", "o", ProviderKind.OpenAiCompatible, url, "m"), null)
            .stream(Request("s", listOf(Message.user("x")))).toList().last() as StreamEvent.Done
        assertEquals("Hi", done.message.text)
        assertEquals("x", done.message.toolUses.single().input["path"]!!.jsonPrimitive.content)
        assertEquals(Usage(7, 3), done.usage); assertEquals(Stop.ToolUse, done.stop)
    }

    @Test fun readsAnthropicStreams() = serve(
        """
        data: {"type":"message_start","message":{"usage":{"input_tokens":5,"cache_read_input_tokens":20}}}

        data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"t1","name":"read"}}

        data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"path\":\"y\"}"}}

        data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":9}}

        """.trimIndent()
    ) { url ->
        val done = AnthropicProvider(ProviderConfig("a", "a", ProviderKind.Anthropic, url, "m"), "k")
            .stream(Request("s", listOf(Message.user("x")))).toList().last() as StreamEvent.Done
        assertEquals("y", done.message.toolUses.single().input["path"]!!.jsonPrimitive.content)
        assertEquals(Usage(25, 9, 20), done.usage)
    }
}
