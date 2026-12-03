package com.cordiact.core.plugin

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import java.io.IOException
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Strict, bounded reader for extension packages. It validates declarations and preserves the
 * exact source snapshot for installation. Evaluation belongs to the isolated runtime.
 */
object ExtensionPackageSource {
    const val MAX_SOURCE_BYTES = 32 * 1024
    const val MAX_TOOLS = 4
    const val MAX_COMMANDS = 4
    const val MAX_TITLE_BYTES = 120
    const val MAX_DESCRIPTION_BYTES = 480
    const val MAX_TEXT_BYTES = 4 * 1024
    private val version = Regex("[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}")

    /** Workspace-relative draft path. Installation uses approved bytes from host storage. */
    fun path(packageId: String): String {
        validateSlug(packageId, "Invalid package ID")
        return "plugins/packages/$packageId.json"
    }

    /**
     * Compiles one exact source snapshot. Host compatibility is checked against [hostVersion] and
     * [hostApi]; callers must pass the running host's values so an older package is rejected rather
     * than silently downgraded.
     */
    fun compile(
        bytes: ByteArray,
        hostVersion: String = EXTENSION_PACKAGE_HOST_VERSION,
        hostApi: Int = EXTENSION_PACKAGE_HOST_API,
    ): ExtensionPackageManifest {
        require(bytes.size in 1..MAX_SOURCE_BYTES) { "Invalid package source size" }
        val sourceBytes = bytes.copyOf()
        val source = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(sourceBytes)).toString()
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("Package source must be valid UTF-8")
        }
        require(!source.startsWith('\uFEFF')) { "Package source must not start with a BOM" }
        val manifest = try {
            JsonReader(StringReader(source)).use { reader ->
                reader.strictness = Strictness.STRICT
                readExtensionPackageManifest(reader, sourceBytes)
            }
        } catch (_: IOException) {
            throw IllegalArgumentException("Invalid package JSON")
        } catch (_: IllegalStateException) {
            throw IllegalArgumentException("Invalid package JSON")
        } catch (_: NumberFormatException) {
            throw IllegalArgumentException("Invalid package JSON")
        }
        require(manifest.hostApi == hostApi) { "Package requires host API ${manifest.hostApi}" }
        require(compareVersions(manifest.minHostVersion, hostVersion) <= 0) {
            "Package requires host version ${manifest.minHostVersion} or newer"
        }
        return manifest
    }

    /** Numeric `major.minor.patch` comparison; callers validate the format first. */
    fun compareVersions(left: String, right: String): Int {
        val a = left.split('.').map { it.toInt() }
        val b = right.split('.').map { it.toInt() }
        for (index in 0..2) {
            val order = a[index].compareTo(b[index])
            if (order != 0) return order
        }
        return 0
    }

    fun isVersion(value: String): Boolean = version.matches(value)
}
