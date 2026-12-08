package com.cordiact.core.linux

import java.security.Signature
import java.security.interfaces.ECPublicKey

const val ROOTFS_REVOCATION_HEADER = "CordiAct Linux rootfs revocations"

fun rootfsRevocationBytes(slots: Set<String>): ByteArray = buildString {
    append(ROOTFS_REVOCATION_HEADER).append('\n')
    append("1\n")
    slots.toList().sorted().forEach { append(it).append('\n') }
}.toByteArray(Charsets.UTF_8)

/** The publisher signs these exact bytes using ECDSA with SHA-256. The key is provisioned by the app build. */
fun LinuxRootfsManifest.signingBytes(): ByteArray =
    listOf("CordiAct Linux rootfs tar.gz", formatVersion, id, version, abi, sizeBytes, sha256)
        .joinToString(separator = "\n", postfix = "\n").toByteArray(Charsets.UTF_8)

fun LinuxRootfsManifest.hasValidSignature(key: ECPublicKey, signature: ByteArray): Boolean {
    if (key.params.curve.field.fieldSize != 256 || signature.size !in 8..72) return false
    return runCatching {
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(signingBytes())
            verify(signature)
        }
    }.getOrDefault(false)
}

fun hasValidRootfsRevocationSignature(key: ECPublicKey, catalog: ByteArray, signature: ByteArray): Boolean {
    if (key.params.curve.field.fieldSize != 256 || signature.size !in 8..72) return false
    return runCatching {
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(catalog)
            verify(signature)
        }
    }.getOrDefault(false)
}
