package example.facepal.facereader.core

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Where the template lives between checks (ADR-0022, decision 4). The core hands over the plain
 * template only to be sealed; it never touches key material. Security review: crypto code.
 */
interface TemplateVault {
    fun save(plain: ByteArray)

    /** The plain template, or null when there is none or it cannot be opened. */
    fun load(): ByteArray?

    /** The sealed template and its key are destroyed, not just forgotten. */
    fun erase()
}

/** A non-exportable AES-256 key. On Android: Keystore, StrongBox when the phone has one. */
interface TemplateKey {
    fun get(): SecretKey

    fun destroy()
}

interface BlobStore {
    fun write(bytes: ByteArray)

    fun read(): ByteArray?

    fun delete()
}

/** A file written whole or not at all (temporary file, then an atomic rename). */
class FileBlobStore(private val file: File) : BlobStore {
    override fun write(bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(bytes)
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    override fun read(): ByteArray? = if (file.isFile) file.readBytes() else null

    override fun delete() {
        if (file.exists()) {
            // Overwrite before deleting; flash storage may keep old blocks, which is why the key
            // is destroyed too.
            file.writeBytes(ByteArray(file.length().toInt()))
            file.delete()
        }
    }
}

/**
 * AES-256-GCM with the template key. Blob: "FRS1" | 12-byte IV | ciphertext and tag. The IV comes
 * from the cipher (Android Keystore keys refuse caller IVs). Bound to its purpose by the
 * associated data, so a blob sealed for anything else does not open here.
 */
class SealedTemplateVault(private val key: TemplateKey, private val store: BlobStore) : TemplateVault {
    override fun save(plain: ByteArray) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key.get())
        cipher.updateAAD(AAD)
        val iv = cipher.iv
        check(iv.size == IV_BYTES) { "unexpected IV length" }
        val sealed = cipher.doFinal(plain)
        store.write(MAGIC + iv + sealed)
    }

    override fun load(): ByteArray? {
        val blob = store.read() ?: return null
        if (blob.size < MAGIC.size + IV_BYTES + TAG_BYTES || !blob.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = blob.copyOfRange(MAGIC.size, MAGIC.size + IV_BYTES)
            cipher.init(Cipher.DECRYPT_MODE, key.get(), GCMParameterSpec(TAG_BYTES * 8, iv))
            cipher.updateAAD(AAD)
            cipher.doFinal(blob, MAGIC.size + IV_BYTES, blob.size - MAGIC.size - IV_BYTES)
        } catch (e: java.security.GeneralSecurityException) {
            null // tampered, or sealed under a key that is gone: the customer enrols again
        }
    }

    override fun erase() {
        store.delete()
        key.destroy()
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        val MAGIC = "FRS1".toByteArray(Charsets.US_ASCII)
        val AAD = "facereader-template-v1".toByteArray(Charsets.US_ASCII)
    }
}
