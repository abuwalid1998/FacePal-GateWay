package example.facepal.facereader.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class SealedTemplateVaultTest {
    @TempDir
    lateinit var dir: File

    private val plain = ByteArray(300) { (it * 7).toByte() }

    @Test
    fun `seals, opens and never stores the plain bytes`() {
        val file = File(dir, "t.bin")
        val vault = SealedTemplateVault(SoftwareKey(), FileBlobStore(file))
        assertNull(vault.load())
        vault.save(plain)
        assertArrayEquals(plain, vault.load())
        val stored = file.readBytes()
        assertFalse(stored.toList().windowed(16).any { it == plain.take(16) })
        assertTrue(stored.copyOfRange(0, 4).contentEquals("FRS1".toByteArray()))
    }

    @Test
    fun `a tampered blob or another key does not open`() {
        val file = File(dir, "t.bin")
        SealedTemplateVault(SoftwareKey(), FileBlobStore(file)).save(plain)
        assertNull(SealedTemplateVault(SoftwareKey(), FileBlobStore(file)).load())

        val key = SoftwareKey()
        val vault = SealedTemplateVault(key, FileBlobStore(file))
        vault.save(plain)
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes.last() + 1).toByte()
        file.writeBytes(bytes)
        assertNull(vault.load())
    }

    @Test
    fun `erase removes the blob and destroys the key`() {
        val key = SoftwareKey()
        val file = File(dir, "t.bin")
        val vault = SealedTemplateVault(key, FileBlobStore(file))
        vault.save(plain)
        vault.erase()
        assertFalse(file.exists())
        assertTrue(key.destroyed)
        assertNull(vault.load())
    }
}
