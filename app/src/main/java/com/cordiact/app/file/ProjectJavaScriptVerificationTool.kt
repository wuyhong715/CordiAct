package com.cordiact.app.file

import com.cordiact.core.development.JavaScriptVerificationSnapshot
import com.cordiact.core.development.ProjectChangeSets
import com.cordiact.core.development.ProjectJavaScriptVerification
import com.cordiact.core.development.ProjectTaskVerification
import com.cordiact.core.file.FILE_MANAGER_PLUGIN_ID
import com.cordiact.core.plugin.ManagedPlugin
import com.cordiact.core.plugin.PluginSpec
import com.cordiact.core.plugin.PluginTarget
import com.cordiact.core.plugin.PackageScriptRuntime
import com.cordiact.core.plugin.PluginInstanceId
import com.cordiact.core.security.ToolEffectClass
import com.cordiact.core.tool.GlobalToolPublication
import com.cordiact.core.tool.ToolActivationContext
import com.cordiact.core.tool.ToolDefinition
import com.cordiact.core.tool.ToolDefinitionRegistry
import com.cordiact.core.tool.ToolDescriptor
import com.cordiact.core.tool.ToolInputSchema
import com.cordiact.core.tool.ToolParameter
import com.cordiact.core.tool.ToolResult
import com.cordiact.core.tool.ToolValue
import com.cordiact.core.tool.ToolValueType
import com.cordiact.core.tool.ToolVisibilityGate
import com.google.gson.JsonParser

internal const val VERIFY_PROJECT_JS_TOOL_ID = "workspace.development.verify_javascript"
internal const val PROJECT_JAVASCRIPT_PLUGIN_ID = "core.project-javascript"

internal fun projectJavaScriptPluginSpec() = PluginSpec(
    PROJECT_JAVASCRIPT_PLUGIN_ID, "0.1.0", PluginTarget.ANDROID_ISOLATED_JS,
    dependencies = setOf(FILE_MANAGER_PLUGIN_ID),
)

internal class ProjectJavaScriptPlugin(
    private val registry: ToolDefinitionRegistry,
    private val verification: ProjectJavaScriptVerification,
    private val scripts: PackageScriptRuntime,
    private val changes: ProjectChangeSets?,
    private val visible: (ToolActivationContext) -> Boolean,
) : ManagedPlugin {
    override val spec = projectJavaScriptPluginSpec()
    private var publication: AutoCloseable? = null

    @Synchronized override fun onEnable() {
        if (publication == null) publication = registerProjectJavaScriptVerification(registry, verification, scripts, changes, visible)
    }

    @Synchronized override fun onDisable() {
        publication?.close()
        publication = null
    }
}

private fun registerProjectJavaScriptVerification(
    registry: ToolDefinitionRegistry,
    verification: ProjectJavaScriptVerification,
    scripts: PackageScriptRuntime,
    changes: ProjectChangeSets?,
    visible: (ToolActivationContext) -> Boolean,
): AutoCloseable {
    val descriptor = ToolDescriptor(
        VERIFY_PROJECT_JS_TOOL_ID, "Run JavaScript project tests",
        "Run a project-relative .js or .cjs test entry in an isolated JavaScript runtime. " +
            "The entry should call test(name, () => assert(condition, message)). " +
            "Use require('./relative-file') for synchronous local CommonJS modules. Supply taskId if verifying as part of an approved project task.",
        ToolInputSchema(listOf(
            ToolParameter("entry", ToolValueType.STRING, required = true),
            ToolParameter("taskId", ToolValueType.STRING, maxLength = 36),
        )),
        PROJECT_JAVASCRIPT_PLUGIN_ID, defaultEnabled = true, concurrencySafe = false,
    )
    return registry.publishGlobalBatch(listOf(GlobalToolPublication(ToolDefinition(descriptor) { context, args ->
        val entry = (args.values["entry"] as ToolValue.StringValue).value
        val selection = requireNotNull(context.projectSelection) { "Select a project for this session" }
        val snapshot = verification.capture(selection, entry)
        val taskId = (args.values["taskId"] as? ToolValue.StringValue)?.value
        if (taskId != null) requireNotNull(changes).beginVerification(selection, taskId, entry)
        val results = try {
            scripts.open(PluginInstanceId(PROJECT_JAVASCRIPT_PLUGIN_ID, context.workspaceId)).use { script ->
                val output = script.evaluate(javascriptProgram(snapshot), ByteArray(0))
                parseJavaScriptReport(output.decodeToString())
            }
        } catch (interrupted: InterruptedException) {
            if (taskId != null) {
                // The execution may have reached the isolated worker before cancellation. Keep
                // the consumed budget and make the outcome visible as unknown instead of leaving
                // a task that appears to have no verification attempt.
                runCatching {
                    requireNotNull(changes).finishVerification(
                        selection, taskId, ProjectTaskVerification(entry, snapshot.revision, "UNKNOWN"),
                    )
                }
            }
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (failure: Exception) {
            JavaScriptReport("ERROR", emptyList(), failure.message?.take(256) ?: "JavaScript execution failed")
        }
        if (taskId != null) {
            requireNotNull(changes).finishVerification(selection, taskId, ProjectTaskVerification(entry, snapshot.revision, results.status))
        }
        val output = buildMap {
            put("status", ToolValue.StringValue(results.status))
            put("revision", ToolValue.StringValue(snapshot.revision))
            put("entry", ToolValue.StringValue(snapshot.entry))
            results.error?.let { put("error", ToolValue.StringValue(it)) }
            put("cases", ToolValue.ArrayValue(results.cases))
        }
        ToolResult(output, metadata = output + ("projectId" to ToolValue.StringValue(selection.projectId)))
    }, ToolVisibilityGate(visible), ToolEffectClass.BOUNDED_WORKSPACE_READ)))
}

private data class JavaScriptReport(val status: String, val cases: List<ToolValue>, val error: String? = null)

private fun parseJavaScriptReport(text: String): JavaScriptReport {
    val report = JsonParser.parseString(text).asJsonObject
    val error = report.get("error")?.takeUnless { it.isJsonNull }?.asString?.take(256)
    val cases = report.getAsJsonArray("cases").map { it.asJsonObject }
    require(cases.size <= 8)
    val status = when {
        error != null || cases.isEmpty() -> "ERROR"
        cases.any { !it.get("passed").asBoolean } -> "FAILED"
        else -> "PASSED"
    }
    return JavaScriptReport(status, cases.map { item ->
        ToolValue.ObjectValue(buildMap {
            put("name", ToolValue.StringValue(item.get("name").asString.take(80)))
            put("passed", ToolValue.BooleanValue(item.get("passed").asBoolean))
            item.get("error")?.let { put("error", ToolValue.StringValue(it.asString.take(128))) }
        })
    }, error ?: "No test cases ran".takeIf { cases.isEmpty() })
}

/** Sources are data in the outer program. Function compilation takes place inside the isolated worker. */
internal fun javascriptProgram(snapshot: JavaScriptVerificationSnapshot): ByteArray {
    val gson = com.google.gson.GsonBuilder().disableHtmlEscaping().create()
    return """
        (function () {
            const files = JSON.parse(${gson.toJson(gson.toJson(snapshot.modules))});
            const entry = ${gson.toJson(snapshot.entry)};
            // Keep the runner compatible with the pinned QuickJS-NG version as well as newer
            // JavaScript engines. Object.hasOwn was added after the oldest supported runtime.
            const own = (object, key) => Object.prototype.hasOwnProperty.call(object, key);
            const cache = Object.create(null);
            const makeFunction = Function;
            const stringify = JSON.stringify;
            const toString = String;
            const cases = [];
            function shorten(value, max) { return toString(value).replace(/[\u0000-\u001f\u007f]/g, " ").slice(0, max); }
            function resolve(from, specifier) {
                if (typeof specifier !== "string" || !/^(\.\/|\.\.\/)/.test(specifier))
                    throw new Error("Only relative project modules can be loaded");
                const path = from.split("/");
                path.pop();
                for (const part of specifier.split("/")) {
                    if (!part || part === ".") continue;
                    if (part === "..") {
                        if (path.length === 0) throw new Error("Module path escapes the project");
                        path.pop();
                    } else path.push(part);
                }
                const key = path.join("/");
                for (const candidate of [key, key + ".js", key + ".cjs", key + "/index.js"]) {
                    if (own(files, candidate)) return candidate;
                }
                throw new Error("Module not in verification snapshot: " + key);
            }
            function assert(condition, message) {
                if (!condition) throw new Error(message === undefined ? "Assertion failed" : toString(message));
            }
            function test(name, body) {
                if (cases.length >= 8) throw new Error("Test case limit exceeded");
                const label = shorten(name, 32);
                try {
                    const result = body();
                    if (result && typeof result.then === "function") throw new Error("Only synchronous test cases are supported");
                    cases.push({ name: label, passed: true });
                } catch (error) {
                    cases.push({ name: label, passed: false, error: shorten(error, 48) });
                }
            }
            function load(path) {
                if (own(cache, path)) return cache[path].exports;
                const module = { exports: {} };
                cache[path] = module;
                try {
                    const run = new makeFunction("module", "exports", "require", "test", "assert", '"use strict";\n' + files[path]);
                    run(module, module.exports, specifier => load(resolve(path, specifier)), test, assert);
                    return module.exports;
                } catch (error) {
                    delete cache[path];
                    throw error;
                }
            }
            let error = null;
            try { load(entry); }
            catch (failure) { error = shorten(failure, 96); }
            return stringify({ cases, error });
        })
    """.trimIndent().encodeToByteArray()
}
