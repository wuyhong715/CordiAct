package com.cordiact.app.linux

import android.content.Context
import com.cordiact.core.linux.LinuxRootfsManifest
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** Owns the private on-device directories used by Linux workspaces. */
class LinuxWorkspaceDirectories(context: Context) {
    private val appPrivateRoot = File(context.applicationContext.noBackupFilesDir, "cordiact")
    private val root = File(context.applicationContext.noBackupFilesDir, "linux-workspaces-v2")

    fun workspace(workspaceId: String): File {
        require(workspaceId.matches(ID_PATTERN)) { "Invalid Linux workspace id" }
        // WorkspaceManagerPlugin stores the canonical workspace root at this deterministic path.
        // Linux commands therefore see the same project, Git metadata, and exports as the App
        // file manager. The old private Linux copy is intentionally not used in production.
        val workspaces = File(appPrivateRoot, "workspaces")
        require(!Files.isSymbolicLink(appPrivateRoot.toPath()) && !Files.isSymbolicLink(workspaces.toPath())) {
            "CordiAct workspace storage cannot be a symbolic link"
        }
        return File(workspaces, UUID.nameUUIDFromBytes(workspaceId.toByteArray()).toString()).also {
            require(!Files.isSymbolicLink(it.toPath())) { "CordiAct workspace root cannot be a symbolic link" }
        }
    }

    fun rootfs(workspaceId: String, manifest: LinuxRootfsManifest): File {
        require(workspaceId.matches(ID_PATTERN)) { "Invalid Linux workspace id" }
        val images = File(root, "images")
        require(!Files.isSymbolicLink(root.toPath()) && !Files.isSymbolicLink(images.toPath())) {
            "Linux image storage cannot be a symbolic link"
        }
        val workspaceImages = File(images, workspaceId)
        require(!Files.isSymbolicLink(workspaceImages.toPath())) { "Linux workspace image directory cannot be a symbolic link" }
        return File(workspaceImages, manifest.slotName()).also {
            require(!Files.isSymbolicLink(it.toPath())) { "Linux image slot cannot be a symbolic link" }
        }
    }

    fun rootfsSlots(): Sequence<File> =
        File(root, "images").listFiles().orEmpty().asSequence()
            .filter { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
            .flatMap { it.listFiles().orEmpty().asSequence() }

    fun ensureWorkspace(workspaceId: String): File = workspace(workspaceId).also {
        val existed = it.isDirectory
        require(it.mkdirs() || it.isDirectory) { "Unable to create Linux workspace '$workspaceId'" }
        if (!existed) {
            File(it, OWNERSHIP_MARKER).apply {
                writeText("cordiact-linux-workspace-v2\n")
                setReadable(false, false)
                setWritable(false, false)
                setExecutable(false, false)
            }
        }
    }

    fun deleteWorkspace(workspaceId: String) {
        // A registered CordiAct workspace is user data. Only remove roots created solely for a
        // runtime fixture or an unregistered workspace, identified by our private marker.
        val directory = workspace(workspaceId)
        if (File(directory, OWNERSHIP_MARKER).isFile) directory.deleteRecursively()
    }

    fun deleteRootfs(workspaceId: String, manifest: LinuxRootfsManifest) {
        val slot = rootfs(workspaceId, manifest)
        slot.deleteRecursively()
        slot.parentFile?.takeIf { it.listFiles().isNullOrEmpty() }?.delete()
    }

    companion object {
        private val ID_PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,127}")
        private const val OWNERSHIP_MARKER = ".cordiact-linux-owned"
    }
}
