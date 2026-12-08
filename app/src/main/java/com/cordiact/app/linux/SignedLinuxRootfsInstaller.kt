package com.cordiact.app.linux

import com.cordiact.core.linux.LinuxRootfsManifest
import com.cordiact.core.linux.hasValidSignature
import com.cordiact.core.linux.hasValidRootfsRevocationSignature
import com.cordiact.core.linux.ROOTFS_REVOCATION_HEADER
import com.cordiact.core.linux.rootfsRevocationBytes
import com.cordiact.core.linux.signingBytes
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.util.zip.GZIPInputStream

interface LinuxRootfsInstaller {
    fun availableManifests(): List<LinuxRootfsManifest> = emptyList()
    fun install(manifest: LinuxRootfsManifest, slot: File): Boolean
    fun installedManifest(slot: File): LinuxRootfsManifest?
}

class UnavailableLinuxRootfsInstaller : LinuxRootfsInstaller {
    override fun install(manifest: LinuxRootfsManifest, slot: File): Boolean = false
    override fun installedManifest(slot: File): LinuxRootfsManifest? = null
}

/** Installs a signed, content-addressed tar.gz into a version directory. */
class SignedLinuxRootfsInstaller(
    private val key: () -> ECPublicKey?,
    private val availableAbis: Set<String>,
    private val listArtifacts: () -> List<String>,
    private val openArtifact: (name: String) -> InputStream,
    private val isRevoked: (LinuxRootfsManifest) -> Boolean = { false },
) : LinuxRootfsInstaller {
    private val signedRevocations by lazy {
        val publisher = key() ?: return@lazy null
        val artifacts = listArtifacts().toSet()
        if ("revocations" !in artifacts || "revocations.sig" !in artifacts) return@lazy emptySet<String>()
        runCatching {
            val catalog = openArtifact("revocations").use { it.readBounded(MAX_REVOCATION_BYTES) }
            val signature = openArtifact("revocations.sig").use { it.readBounded(MAX_SIGNATURE_BYTES) }
            require(catalog.toString(Charsets.UTF_8).startsWith("$ROOTFS_REVOCATION_HEADER\n1\n"))
            require(hasValidRootfsRevocationSignature(publisher, catalog, signature))
            catalog.toString(Charsets.UTF_8).lineSequence().drop(2).filter(String::isNotBlank).toSet()
        }.getOrNull()
    }

    private val available by lazy {
        val publisher = key() ?: return@lazy emptyList()
        val revoked = signedRevocations ?: return@lazy emptyList()
        val artifacts = listArtifacts().toSet()
        artifacts.asSequence().filter { it.matches(Regex("[a-f0-9]{64}\\.manifest")) }.sorted().take(100)
            .mapNotNull { artifact ->
                runCatching {
                    val bytes = openArtifact(artifact).use { it.readBounded(512) }
                    val manifest = decodeManifest(bytes)
                    val reference = manifest.slotName()
                    if (artifact != "$reference.manifest" || archiveName(manifest, artifacts) !in artifacts) return@runCatching null
                    val signature = openArtifact("$reference.sig").use { it.readBounded(MAX_SIGNATURE_BYTES) }
                    manifest.takeIf { it.hasValidSignature(publisher, signature) &&
                        it.slotName() !in revoked && !isRevoked(it) }
                }.getOrNull()
            }.toList()
    }

    override fun availableManifests(): List<LinuxRootfsManifest> = available

    override fun install(manifest: LinuxRootfsManifest, slot: File): Boolean {
        val publisher = key() ?: return false
        val revoked = signedRevocations ?: return false
        require(manifest.slotName() !in revoked) { "Rootfs manifest has been revoked" }
        require(!isRevoked(manifest)) { "Rootfs manifest has been revoked" }
        require(manifest.abi in availableAbis) { "Rootfs ABI does not match this device" }
        require(manifest.sizeBytes <= MAX_ARCHIVE_BYTES) { "Rootfs archive exceeds the size limit" }
        require(slot.name == manifest.slotName()) { "Rootfs installation requested the wrong slot" }
        if (installedManifest(slot) == manifest) return true
        check(!Files.exists(slot.toPath(), NOFOLLOW_LINKS)) { "Rootfs slot already exists without a valid receipt" }

        val signature = try {
            openArtifact("${manifest.slotName()}.sig").use { it.readBounded(MAX_SIGNATURE_BYTES) }
        } catch (_: FileNotFoundException) {
            return false
        }
        require(manifest.hasValidSignature(publisher, signature)) { "Invalid rootfs publisher signature" }

        val parent = checkNotNull(slot.parentFile).toPath()
        val temporary = Files.createTempDirectory(parent, ".installing-")
        try {
            val archive = temporary.resolve("archive.tar.gz")
            val artifact = archiveName(manifest, listArtifacts().toSet())
            openArtifact(artifact).use { input -> checkArchive(input, archive, manifest) }
            val root = Files.createDirectory(temporary.resolve(ROOT))
            extractArchive(archive, root)
            Files.delete(archive)
            Files.write(temporary.resolve(MANIFEST), manifest.signingBytes())
            Files.write(temporary.resolve(SIGNATURE), signature)
            try {
                Files.move(temporary, slot.toPath(), ATOMIC_MOVE)
            } catch (failure: FileAlreadyExistsException) {
                if (installedManifest(slot) != manifest) throw failure
            }
            return true
        } finally {
            // The scratch path disappears on successful publication. Do not follow archived links.
            if (Files.exists(temporary, NOFOLLOW_LINKS)) {
                Files.walk(temporary).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        }
    }

    override fun installedManifest(slot: File): LinuxRootfsManifest? = runCatching {
        val publisher = key() ?: return null
        if (!Files.isDirectory(slot.toPath(), NOFOLLOW_LINKS) ||
            !Files.isDirectory(File(slot, ROOT).toPath(), NOFOLLOW_LINKS)) return null
        val manifest = decodeManifest(File(slot, MANIFEST).readRegularFile(512))
        if (slot.name != manifest.slotName()) return null
        val signature = File(slot, SIGNATURE).readRegularFile(MAX_SIGNATURE_BYTES)
        val revoked = signedRevocations ?: return null
        manifest.takeIf { it.hasValidSignature(publisher, signature) &&
            it.slotName() !in revoked && !isRevoked(it) }
    }.getOrNull()

    private fun decodeManifest(bytes: ByteArray): LinuxRootfsManifest {
        val fields = bytes.toString(Charsets.UTF_8).split('\n')
        require(fields.size == 8) { "Malformed rootfs manifest" }
        val manifest = LinuxRootfsManifest(fields[2], fields[3], fields[4], fields[6], fields[5].toLong(), fields[1].toInt())
        require(manifest.abi in availableAbis && manifest.sizeBytes <= MAX_ARCHIVE_BYTES &&
            bytes.contentEquals(manifest.signingBytes())) { "Unsupported rootfs manifest" }
        return manifest
    }

    private fun archiveName(manifest: LinuxRootfsManifest, artifacts: Set<String>): String {
        val name = "${manifest.sha256}.tgz"
        return if (name in artifacts) name else "${manifest.sha256}.tar.gz"
    }

    private fun checkArchive(input: InputStream, archive: Path, manifest: LinuxRootfsManifest) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        Files.newOutputStream(archive).use { output ->
            var remaining = manifest.sizeBytes
            while (remaining > 0) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Rootfs installation interrupted")
                val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                require(count > 0) { "Rootfs archive ended before the signed size" }
                output.write(buffer, 0, count)
                digest.update(buffer, 0, count)
                remaining -= count
            }
            require(input.read() == -1) { "Rootfs archive exceeds the signed size" }
        }
        require(digest.digest().joinToString("") { "%02x".format(it) } == manifest.sha256) { "Rootfs archive SHA-256 mismatch" }
    }

    private fun extractArchive(archive: Path, root: Path) {
        val links = mutableListOf<Pair<Path, Path>>()
        GZIPInputStream(Files.newInputStream(archive)).use { gzip ->
            TarArchiveInputStream(gzip).use { tar ->
                var unpacked = 0L
                var entries = 0
                val paths = hashSetOf<Path>()
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("Rootfs installation interrupted")
                    val entry = tar.nextEntry ?: break
                    require(++entries <= MAX_ENTRIES && tar.canReadEntryData(entry) && !entry.isSparse) {
                        "Unsupported or oversized rootfs archive"
                    }
                    val name = entry.name.removePrefix("./").trimEnd('/')
                    if (name.isEmpty() || name == ".") {
                        require(entry.isDirectory && (entry.name == "./" || entry.name == "."))
                        continue
                    }
                    val target = resolveEntry(root, name)
                    require(paths.add(target)) { "Duplicate rootfs entry" }
                    Files.createDirectories(target.parent)
                    when {
                        entry.isDirectory -> Files.createDirectories(target)
                        entry.isSymbolicLink -> {
                            val link = root.fileSystem.getPath(entry.linkName)
                            require(!link.isAbsolute && target.parent.resolve(link).normalize().startsWith(root)) {
                                "Rootfs link escapes its directory"
                            }
                            links.add(target to link)
                        }
                        entry.isLink -> {
                            val source = resolveEntry(root, entry.linkName.removePrefix("./"))
                            require(Files.isRegularFile(source, NOFOLLOW_LINKS)) { "Rootfs hard link target must be an earlier regular file" }
                            val size = Files.size(source)
                            require(size <= MAX_UNPACKED_BYTES - unpacked) { "Rootfs exceeds unpacked size limit" }
                            // Android app processes cannot create hard links in private storage.
                            Files.copy(source, target, COPY_ATTRIBUTES, NOFOLLOW_LINKS)
                            unpacked += size
                        }
                        entry.isFile -> {
                            require(entry.size in 0..(MAX_UNPACKED_BYTES - unpacked)) { "Rootfs exceeds unpacked size limit" }
                            require(Files.copy(tar, target) == entry.size) { "Rootfs archive has incomplete file data" }
                            unpacked += entry.size
                            if (entry.mode and 0b001_001_001 != 0) check(target.toFile().setExecutable(true, true))
                        }
                        else -> throw IllegalArgumentException("Unsupported rootfs entry type")
                    }
                }
            }
        }
        // Publish archive links only after ordinary files, so extraction never writes through one.
        links.forEach { (target, link) -> Files.createSymbolicLink(target, link) }
        links.forEach { (target, _) -> require(target.toRealPath().startsWith(root.toRealPath())) { "Rootfs link escapes its directory" } }
    }

    private fun resolveEntry(root: Path, name: String): Path {
        val parts = name.split('/')
        require(name.length <= 4096 && parts.size <= 128 && parts.none { it.isEmpty() || it == "." || it == ".." } &&
            name.none { it == '\\' || it.isISOControl() }) { "Invalid rootfs archive path" }
        return root.resolve(name)
    }

    companion object {
        internal const val ROOT = "root"
        private const val MANIFEST = "manifest"
        private const val SIGNATURE = "manifest.sig"
        private const val MAX_SIGNATURE_BYTES = 72
        private const val MAX_REVOCATION_BYTES = 256 * 1024
        private const val MAX_ENTRIES = 500_000
        private const val MAX_ARCHIVE_BYTES = 4L * 1024 * 1024 * 1024
        private const val MAX_UNPACKED_BYTES = 12L * 1024 * 1024 * 1024
    }
}

internal fun LinuxRootfsManifest.slotName(): String =
    MessageDigest.getInstance("SHA-256").digest(signingBytes()).joinToString("") { "%02x".format(it) }

private fun File.readRegularFile(limit: Int): ByteArray =
    Files.newInputStream(toPath(), NOFOLLOW_LINKS).use { it.readBounded(limit) }

internal fun InputStream.readBounded(limit: Int): ByteArray {
    val data = ByteArray(limit + 1)
    var offset = 0
    while (offset < data.size) {
        val count = read(data, offset, data.size - offset)
        if (count == -1) break
        check(count > 0) { "Read returned no bytes" }
        offset += count
    }
    require(offset <= limit) { "Rootfs metadata exceeds its size limit" }
    return data.copyOf(offset)
}
