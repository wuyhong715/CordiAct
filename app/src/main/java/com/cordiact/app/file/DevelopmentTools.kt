package com.cordiact.app.file

import com.cordiact.core.development.DevelopmentException
import com.cordiact.core.development.DevelopmentService
import com.cordiact.core.file.FILE_MANAGER_PLUGIN_ID
import com.cordiact.core.file.WorkspaceFileException
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolDefinition
import com.cordiact.core.tool.ToolDefinitionRegistry
import com.cordiact.core.tool.ToolDescriptor
import com.cordiact.core.tool.ToolInputSchema
import com.cordiact.core.tool.ToolParameter
import com.cordiact.core.tool.ToolResult
import com.cordiact.core.tool.ToolValue
import com.cordiact.core.tool.ToolValueType.INTEGER
import com.cordiact.core.tool.ToolValueType.STRING

internal const val DEVELOPMENT_SEARCH_TOOL_ID = "workspace.development.search"
internal const val DEVELOPMENT_READ_TOOL_ID = "workspace.development.read_lines"
internal const val DEVELOPMENT_INSTRUCTIONS_TOOL_ID = "workspace.development.instructions"
internal const val DEVELOPMENT_PREVIEW_TOOL_ID = "workspace.development.preview_text_patch"

internal fun registerDevelopmentTools(registry: ToolDefinitionRegistry, development: DevelopmentService) {
    val path = ToolParameter("path", STRING, required = true, description = "Visible workspace-relative source file")
    val directory = ToolParameter("directory", STRING, description = "Workspace-relative directory. Omit for the workspace root.")
    val revision = ToolParameter("revision", STRING, description = "Revision returned by a previous source read")

    fun register(
        id: String, name: String, description: String, parameters: List<ToolParameter>,
        execute: (String, ToolArguments) -> Map<String, ToolValue>,
    ) {
        registry.register(ToolDefinition(ToolDescriptor(
            id = id, name = name, description = description, ownerPluginId = FILE_MANAGER_PLUGIN_ID,
            defaultEnabled = true, inputSchema = ToolInputSchema(parameters),
        )) { context, arguments ->
            try {
                ToolResult(execute(context.workspaceId, arguments) + ("untrusted" to ToolValue.BooleanValue(true)))
            } catch (error: DevelopmentException) {
                toolError(error.code.name, error.message)
            } catch (error: WorkspaceFileException) {
                toolError(error.code.name, error.message)
            }
        })
    }

    register(DEVELOPMENT_SEARCH_TOOL_ID, "Search workspace source",
        "Find case-sensitive literal text in visible UTF-8 workspace source. Returns one match per line with its file revision.",
        listOf(
            ToolParameter("query", STRING, required = true, maxLength = DevelopmentService.MAX_QUERY_CHARS),
            directory,
            ToolParameter("cursor", STRING, maxLength = 64, description = "Pass nextCursor with the same query and directory."),
            ToolParameter("limit", INTEGER, minimum = 1.0, maximum = DevelopmentService.MAX_SEARCH_RESULTS.toDouble()),
        ),
    ) { workspace, args ->
        val page = development.search(workspace, args.text("query").orEmpty(), args.text("directory").orEmpty(),
            args.text("cursor"), args.number("limit", 25))
        mapOf(
            "matches" to ToolValue.ArrayValue(page.matches.map { match ->
                ToolValue.ObjectValue(mapOf(
                    "path" to string(match.path), "line" to number(match.line), "text" to string(match.text),
                    "revision" to string(match.revision),
                ))
            }),
            "nextCursor" to string(page.nextCursor),
        )
    }

    register(DEVELOPMENT_READ_TOOL_ID, "Read source lines",
        "Read UTF-8 source by 1-based line numbers. Pass the previous revision when opening a search match or continuing a read.",
        listOf(path, revision, ToolParameter("startLine", INTEGER, minimum = 1.0, maximum = Int.MAX_VALUE.toDouble()),
            ToolParameter("count", INTEGER, minimum = 1.0, maximum = DevelopmentService.MAX_READ_LINES.toDouble())),
    ) { workspace, args ->
        val start = args.number("startLine", 1)
        val source = development.readLines(workspace, args.text("path").orEmpty(), start, args.number("count", 50), args.text("revision"))
        mapOf(
            "startLine" to number(start), "revision" to string(source.revision), "nextLine" to number(source.nextLine),
            "lines" to ToolValue.ArrayValue(source.lines.map(::string)),
        )
    }

    register(DEVELOPMENT_INSTRUCTIONS_TOOL_ID, "Find repository instructions",
        "Read AGENTS.md from the workspace root through the supplied directory. Reports source revisions and omitted bodies.",
        listOf(directory),
    ) { workspace, args ->
        val sources = development.instructions(workspace, args.text("directory").orEmpty())
        mapOf("instructions" to ToolValue.ArrayValue(sources.map {
            ToolValue.ObjectValue(mapOf("path" to string(it.path), "revision" to string(it.revision),
                "text" to string(it.text), "status" to string(it.status.name)))
        }))
    }

    register(DEVELOPMENT_PREVIEW_TOOL_ID, "Preview an exact text replacement",
        "Check that a source revision still matches and the original text occurs exactly once. Returns the proposed change for review.",
        listOf(path, revision.copy(required = true),
            ToolParameter("oldText", STRING, required = true, maxLength = DevelopmentService.MAX_PATCH_CHARS),
            ToolParameter("newText", STRING, required = true, maxLength = DevelopmentService.MAX_PATCH_CHARS)),
    ) { workspace, args ->
        val preview = development.preview(workspace, args.text("path").orEmpty(), args.text("revision").orEmpty(),
            args.text("oldText").orEmpty(), args.text("newText").orEmpty())
        mapOf("path" to string(preview.path), "revision" to string(preview.revision), "line" to number(preview.line),
            "oldText" to string(preview.oldText), "newText" to string(preview.newText))
    }
}

private fun ToolArguments.text(name: String): String? = (values[name] as? ToolValue.StringValue)?.value
private fun ToolArguments.number(name: String, default: Int): Int = (values[name] as? ToolValue.NumberValue)?.value?.toInt() ?: default
private fun string(value: String?): ToolValue = value?.let(ToolValue::StringValue) ?: ToolValue.NullValue
private fun number(value: Int?): ToolValue = value?.let { ToolValue.NumberValue(it.toDouble()) } ?: ToolValue.NullValue

private fun toolError(code: String, message: String?) = ToolResult(mapOf(
    "error" to ToolValue.ObjectValue(mapOf("code" to string(code), "message" to string(message))),
))
