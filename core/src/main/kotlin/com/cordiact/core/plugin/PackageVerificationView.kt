package com.cordiact.core.plugin

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Only this host-owned verification evidence namespace can feed a package view. */
const val JAVASCRIPT_VERIFICATION_TOOL = "workspace.development.verify_javascript"

data class VerificationViewCase(val name: String, val passed: Boolean, val error: String? = null)

data class VerificationViewReport(
    val status: String,
    val revision: String,
    val entry: String,
    val cases: List<VerificationViewCase>,
    val projectId: String?,
    val error: String? = null,
) {
    fun input(state: String, action: String?): ByteArray = encodeScriptInput(JsonObject().apply {
        add("report", JsonObject().apply {
            addProperty("status", status)
            addProperty("revision", revision)
            addProperty("entry", entry)
            error?.let { addProperty("error", it.take(128)) }
            add("cases", JsonArray().apply {
                cases.take(6).forEach { case ->
                    add(JsonObject().apply {
                        addProperty("name", case.name.take(64))
                        addProperty("passed", case.passed)
                        case.error?.let { addProperty("error", it.take(48)) }
                    })
                }
            })
        })
        addProperty("state", state)
        addProperty("action", action)
    }.toString())

    companion object {
        /** Read the most recent report from trusted assistant-reply metadata. */
        fun latest(metadata: String?): VerificationViewReport? {
            if (metadata == null || metadata.length > 128_000) return null
            return runCatching {
                val root = JsonParser.parseString(metadata)
                val evidence = when {
                    root.isJsonArray -> root.asJsonArray
                    root.isJsonObject -> root.asJsonObject.get("evidence")?.takeIf { it.isJsonArray }?.asJsonArray
                    else -> null
                } ?: return null
                evidence.reversed().firstNotNullOfOrNull { item ->
                    item.takeIf { it.isJsonObject }?.asJsonObject?.let { record ->
                        if (record.text("tool") == JAVASCRIPT_VERIFICATION_TOOL) {
                            record.get("data")?.takeIf { it.isJsonObject }?.asJsonObject?.let(::parse)
                        } else null
                    }
                }
            }.getOrNull()
        }

        private fun parse(value: JsonObject): VerificationViewReport? {
            val status = value.text("status")?.takeIf { it in setOf("PASSED", "FAILED", "ERROR") } ?: return null
            val revision = value.text("revision")?.takeIf { it.length in 1..128 && it.none(Char::isISOControl) } ?: return null
            val entry = value.text("entry")?.takeIf(::safeProjectSourcePath) ?: return null
            val cases = value.get("cases")?.takeIf { it.isJsonArray }?.asJsonArray?.toList().orEmpty().take(64).mapNotNull { item ->
                val row = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val name = row.text("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val passed = row.get("passed")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
                    ?.asBoolean ?: return@mapNotNull null
                VerificationViewCase(name.take(160), passed, row.text("error")?.take(240))
            }
            return VerificationViewReport(status, revision, entry, cases, value.text("projectId"), value.text("error")?.take(256))
        }
    }
}

fun safeProjectSourcePath(path: String): Boolean =
    path.length in 1..240 && '\\' !in path && path.none(Char::isISOControl) &&
        path.split('/').all { it.isNotBlank() && it != "." && it != ".." && !it.startsWith('.') }

data class VerificationViewAction(val id: String, val label: String)

data class VerificationViewContent(
    val state: String,
    val lines: List<String>,
    val actions: List<VerificationViewAction>,
    val openSource: Boolean,
) {
    companion object {
        fun componentInput(state: String, action: String?, landscape: Boolean): ByteArray = encodeScriptInput(JsonObject().apply {
            addProperty("state", state)
            addProperty("action", action)
            addProperty("landscape", landscape)
        }.toString())

        fun decode(raw: ByteArray, allowSource: Boolean = true): VerificationViewContent {
            require(raw.size in 1..PACKAGE_SCRIPT_MAX_TEXT_BYTES) { "Invalid verification view output size" }
            val root = JsonParser.parseString(raw.decodeToString(throwOnInvalidSequence = true)).asJsonObject
            require(root.keySet().all { it in setOf("state", "lines", "actions", "openSource") })
            val state = requireNotNull(root.text("state")).also { require(it.length <= 256 && it.none(Char::isISOControl)) }
            val lines = root.getAsJsonArray("lines").also { require(it.size() <= 12) }.map {
                require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
                it.asString.checkedText(200)
            }
            val actions = root.getAsJsonArray("actions")?.toList().orEmpty().also { require(it.count() <= 6) }.map {
                val action = it.asJsonObject
                require(action.keySet() == setOf("id", "label"))
                val id = requireNotNull(action.text("id"))
                require(id.matches(Regex("[a-z][a-z0-9-]{0,31}")))
                VerificationViewAction(id, requireNotNull(action.text("label")).checkedText(80))
            }
            require(actions.map { it.id }.toSet().size == actions.size)
            val openSource = root.get("openSource")
            require(openSource == null || (allowSource && openSource.isJsonPrimitive && openSource.asJsonPrimitive.isBoolean && openSource.asBoolean))
            return VerificationViewContent(state, lines, actions, openSource != null)
        }

        private fun String.checkedText(max: Int) = also { require(it.isNotBlank() && it.length <= max && it.none(Char::isISOControl)) }
    }
}

private fun JsonObject.text(key: String): String? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
