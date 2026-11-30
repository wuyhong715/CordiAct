package com.cordiact.core.plugin

import com.cordiact.core.tool.InMemoryToolDefinitionRegistry
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolValue
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull

class StatefulPackageToolTest {
    @Test
    fun `isolates state by invocation session and drops it at plugin withdrawal`() {
        val manifest = ExtensionPackageSource.compile("""
            {"schemaVersion":19,"id":"counter","version":"1.0.0","title":"Counter","description":"Session counter",
            "host":{"api":1,"minVersion":"0.1.0"},"capabilities":["tool.publish","tool.script.execute"],
            "tools":[{"name":"count","description":"Count calls","kind":"text_script","source":"(x) => x","useState":true}],
            "commands":[]}
        """.trimIndent().encodeToByteArray())
        val kernel = PluginKernel()
        val registry = InMemoryToolDefinitionRegistry()
        val tools = PluginToolContributions(registry)
        val instance = PluginInstanceId("pkg.counter", "workspace")
        val runtime = PackageScriptRuntime {
            object : PackageScriptSession {
                override fun evaluate(source: ByteArray, input: ByteArray): ByteArray {
                    val frame = JsonParser.parseString(input.decodeToString()).asJsonObject
                    val count = (frame.get("state").asString.toIntOrNull() ?: 0) + 1
                    return """{"state":"$count","text":"$count"}""".encodeToByteArray()
                }
                override fun close() = Unit
            }
        }
        val plugin = object : ContextPlugin {
            override fun start(context: PluginContext) = tools.registerDeclarativePackage(context, manifest, scriptRuntime = runtime)
        }
        kernel.register(instance, plugin)
        kernel.enable(instance)
        val otherInstance = PluginInstanceId("pkg.counter", "other-workspace")
        kernel.register(otherInstance, plugin)
        kernel.enable(otherInstance)
        val toolId = "extension.pkg.counter.count"
        val old = requireNotNull(registry.getIn(toolId, "workspace", "first"))
        val args = ToolArguments(mapOf("text" to ToolValue.StringValue("count")))
        fun call(sessionId: String?) = requireNotNull(registry.getIn(toolId, "workspace", sessionId)).executor.invoke(
            ToolInvocationContext("workspace", sessionId = sessionId), args,
        ).values["text"]

        assertEquals(ToolValue.StringValue("1"), call("first"))
        assertEquals(ToolValue.StringValue("2"), call("first"))
        assertEquals(ToolValue.StringValue("1"), call("second"))
        val otherWorkspace = requireNotNull(registry.getIn(toolId, "other-workspace", "first"))
        assertEquals(
            ToolValue.StringValue("1"),
            otherWorkspace.executor.invoke(ToolInvocationContext("other-workspace", sessionId = "first"), args).values["text"],
        )
        assertFails { call(null) }
        kernel.disable(otherInstance)
        kernel.disable(instance)
        assertNull(registry.getIn(toolId, "workspace", "first"))
        assertFails { old.executor.invoke(ToolInvocationContext("workspace", sessionId = "first"), args) }
        kernel.enable(instance)
        assertEquals(ToolValue.StringValue("1"), call("first"))
    }
}
