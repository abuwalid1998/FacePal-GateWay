package example.facepal.dashboardbff.support

import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.io.File
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/** The bank's SFTP server: a real one, with keys made now, letting in one user with one key. */
class FakeSftp {
    private val root = Files.createTempDirectory("sftp-root")
    private val client = pair()
    private val server = SshServer.setUpDefaultServer()

    @Volatile private var host = pair()

    @Volatile var down = false

    val folder: File = root.resolve("facepal").toFile().also { it.mkdirs() }
    val clientKey: File = Files.createTempFile("sftp-client", ".pem").toFile()

    init {
        // As ssh-keygen writes it.
        clientKey.outputStream().use { OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(client, "facepal", null, it) }
        server.host = "127.0.0.1"
        server.port = 0
        server.keyPairProvider = KeyPairProvider { listOf(host) }
        server.setPublickeyAuthenticator { user, key, _ -> !down && user == USER && KeyUtils.compareKeys(key, client.public) }
        server.subsystemFactories = listOf(SftpSubsystemFactory())
        server.fileSystemFactory = VirtualFileSystemFactory(root)
        server.start()
    }

    val address = "127.0.0.1:${server.port}"
    val hostKey: String = PublicKeyEntry.toString(host.public)

    /** While [block] runs, whoever answers at this address has another host key. */
    fun impostor(block: () -> Unit) {
        val real = host
        host = pair()
        try {
            block()
        } finally {
            host = real
        }
    }

    private fun pair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    companion object {
        const val USER = "facepal-reports"
    }
}
