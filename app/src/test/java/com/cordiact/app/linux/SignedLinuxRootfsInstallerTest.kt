package com.cordiact.app.linux

import com.cordiact.core.linux.LinuxRootfsManifest
import com.cordiact.core.linux.signingBytes
import com.cordiact.core.linux.rootfsRevocationBytes
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.zip.GZIPOutputStream

class SignedLinuxRootfsInstallerTest {
    @get:Rule val files = TemporaryFolder()
    private val publisher = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    private val payload = tarball("usr/bin/fixture")

    @Test
    fun validArtifactPublishesVersionAndCanBeReopened() {
        val manifest = manifest(payload)
        val slot = File(files.root, manifest.slotName())
        val installer = installer(manifest)
        assertEquals(listOf(manifest), installer.availableManifests())
        assertTrue(installer.install(manifest, slot))
        assertTrue(File(slot, "root/usr/bin/fixture").canExecute())
        assertEquals("fixture", File(slot, "root/usr/bin/fixture").readText())
        assertEquals(manifest, installer.installedManifest(slot))
        assertTrue(installer.install(manifest, slot))
        File(slot, "manifest.sig").writeText("invalid signature")
        assertNull(installer.installedManifest(slot))
        assertThrows(IllegalStateException::class.java) { installer.install(manifest, slot) }
    }

    @Test
    fun keepsSupportingLegacyArchiveNames() {
        val manifest = manifest(payload)
        val slot = File(files.root, manifest.slotName())
        val installer = installer(manifest, archiveSuffix = "tar.gz")
        assertEquals(listOf(manifest), installer.availableManifests())
        assertTrue(installer.install(manifest, slot))
        assertEquals(manifest, installer.installedManifest(slot))
    }

    @Test
    fun hardLinkEntriesRetainContentsAndExecutablePermission() {
        val archive = tarball("usr/bin/fixture", hardLink = "usr/bin/alias")
        val manifest = manifest(archive)
        val slot = File(files.root, manifest.slotName())
        assertTrue(installer(manifest, archive = archive).install(manifest, slot))
        val alias = File(slot, "root/usr/bin/alias")
        assertEquals("fixture", alias.readText())
        assertTrue(alias.canExecute())
        assertFalse(Files.isSameFile(alias.toPath(), File(slot, "root/usr/bin/fixture").toPath()))
    }

    @Test
    fun rejectsChangedManifestBytesArchiveAndDeviceAbiBeforePublication() {
        val manifest = manifest(payload)
        val slot = File(files.root, manifest.slotName())
        val badSignature = installer(manifest, signedMetadata = manifest.copy(version = "2"))
        assertEquals(emptyList<LinuxRootfsManifest>(), badSignature.availableManifests())
        assertThrows(IllegalArgumentException::class.java) { badSignature.install(manifest, slot) }
        val changed = payload.clone().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertThrows(IllegalArgumentException::class.java) { installer(manifest, archive = changed).install(manifest, slot) }
        assertThrows(IllegalArgumentException::class.java) { installer(manifest, abi = "arm64-v8a").install(manifest, slot) }
        assertFalse(installer(manifest, trusted = false).install(manifest, slot))
        assertFalse(slot.exists())
        assertEquals(emptyList<String>(), files.root.list()!!.toList())
    }

    @Test
    fun rejectsTraversalEvenFromTrustedPublisher() {
        val unsafe = tarball("../outside")
        val manifest = manifest(unsafe)
        val slot = File(files.root, manifest.slotName())
        assertThrows(IllegalArgumentException::class.java) { installer(manifest, archive = unsafe).install(manifest, slot) }
        assertEquals(emptyList<String>(), files.root.list()!!.toList())
    }

    @Test
    fun revokedManifestIsUnavailableAndCannotBeInstalled() {
        val manifest = manifest(payload)
        val slot = File(files.root, manifest.slotName())
        val installer = installer(manifest, revoked = { it == manifest })
        assertTrue(installer.availableManifests().isEmpty())
        assertThrows(IllegalArgumentException::class.java) { installer.install(manifest, slot) }
        assertFalse(slot.exists())
    }

    @Test
    fun signedRevocationCatalogIsAppliedBeforeInstallation() {
        val manifest = manifest(payload)
        val slot = File(files.root, manifest.slotName())
        val installer = installer(manifest, catalogRevoked = true)
        assertTrue(installer.availableManifests().isEmpty())
        assertThrows(IllegalArgumentException::class.java) { installer.install(manifest, slot) }
    }

    private fun manifest(archive: ByteArray) = LinuxRootfsManifest(
        "fixture", "1", "x86_64",
        MessageDigest.getInstance("SHA-256").digest(archive).joinToString("") { "%02x".format(it) },
        archive.size.toLong(),
    )

    private fun installer(
        manifest: LinuxRootfsManifest,
        signedMetadata: LinuxRootfsManifest = manifest,
        archive: ByteArray = payload,
        abi: String = "x86_64",
        trusted: Boolean = true,
        revoked: (LinuxRootfsManifest) -> Boolean = { false },
        catalogRevoked: Boolean = false,
        archiveSuffix: String = "tgz",
    ): SignedLinuxRootfsInstaller {
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(publisher.private)
            update(signedMetadata.signingBytes())
            sign()
        }
        val artifacts = mutableMapOf(
            "${manifest.slotName()}.manifest" to manifest.signingBytes(),
            "${manifest.slotName()}.sig" to signature,
            "${manifest.sha256}.$archiveSuffix" to archive,
        )
        if (catalogRevoked) {
            val catalog = rootfsRevocationBytes(setOf(manifest.slotName()))
            val catalogSignature = Signature.getInstance("SHA256withECDSA").run {
                initSign(publisher.private)
                update(catalog)
                sign()
            }
            artifacts["revocations"] = catalog
            artifacts["revocations.sig"] = catalogSignature
        }
        val key = publisher.public as ECPublicKey
        return SignedLinuxRootfsInstaller(
            { key.takeIf { trusted } }, setOf(abi), { artifacts.keys.toList() },
            { artifacts.getValue(it).inputStream() }, revoked,
        )
    }

    private fun tarball(path: String, hardLink: String? = null): ByteArray {
        val compressed = ByteArrayOutputStream()
        TarArchiveOutputStream(GZIPOutputStream(compressed)).use { tar ->
            val data = "fixture".toByteArray()
            tar.putArchiveEntry(TarArchiveEntry(path).apply { size = data.size.toLong(); mode = 0b111_101_101 })
            tar.write(data)
            tar.closeArchiveEntry()
            if (hardLink != null) {
                tar.putArchiveEntry(TarArchiveEntry(hardLink, TarConstants.LF_LINK).apply { linkName = path })
                tar.closeArchiveEntry()
            }
        }
        return compressed.toByteArray()
    }
}
