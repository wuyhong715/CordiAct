package com.cordiact.core.plugin

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken

private val slug = Regex("[a-z][a-z0-9-]{1,23}")

internal inline fun JsonReader.readPackageObject(name: String, readField: (String) -> Unit): Int {
    require(peek() == JsonToken.BEGIN_OBJECT) { "Package $name must be an object" }
    beginObject()
    val fields = mutableSetOf<String>()
    while (hasNext()) {
        val field = nextName()
        require(fields.add(field)) { "Duplicate package $name field" }
        readField(field)
    }
    endObject()
    return fields.size
}

internal fun JsonReader.readPackageLabel(maxBytes: Int, name: String): String =
    readString().validatedText(maxBytes, multiline = false, error = "Invalid package $name")

internal fun JsonReader.readString(): String {
    require(peek() == JsonToken.STRING) { "Package field must be a JSON string" }
    return nextString()
}

internal fun validateSlug(value: String, error: String) = require(slug.matches(value)) { error }

internal fun String.validatedText(maxBytes: Int, multiline: Boolean, error: String): String {
    require(isNotBlank() && length <= maxBytes) { error }
    var offset = 0
    while (offset < length) {
        val codePoint = codePointAt(offset)
        when (Character.getType(codePoint)) {
            Character.CONTROL.toInt() -> {
                require(multiline && (codePoint == '\n'.code || codePoint == '\t'.code)) { error }
            }
            Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
            Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> throw IllegalArgumentException(error)
        }
        offset += Character.charCount(codePoint)
    }
    require(toByteArray(Charsets.UTF_8).size <= maxBytes) { error }
    return this
}
