package com.cordiact.app.linux

import android.content.Context
import java.io.File

/** Owns the private on-device directories used by Linux workspaces. */
class LinuxWorkspaceDirectories(context: Context) {
    private val root = File(context.applicationContext.filesDir, ROOT_DIRECTORY)

    init {
        require(root.mkdirs() || root.isDirectory) { "Unable to create Linux workspace directory" }
    }

    fun workspace(workspaceId: String): File {
        require(workspaceId.matches(ID_PATTERN)) { "Invalid Linux workspace id" }
        return File(root, workspaceId)
    }

    fun rootfs(manifestId: String): File {
        require(manifestId.matches(ID_PATTERN)) { "Invalid Linux rootfs id" }
        return File(root, "rootfs/$manifestId")
    }

    fun rootfsDirectory(): File = File(root, "rootfs").also {
        require(it.mkdirs() || it.isDirectory) { "Unable to create Linux rootfs directory" }
    }

    fun ensureWorkspace(workspaceId: String): File = workspace(workspaceId).also {
        require(it.mkdirs() || it.isDirectory) { "Unable to create Linux workspace '$workspaceId'" }
    }

    fun deleteWorkspace(workspaceId: String) {
        workspace(workspaceId).deleteRecursively()
    }

    companion object {
        private const val ROOT_DIRECTORY = "linux-workspaces"
        private val ID_PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,127}")
    }
}
