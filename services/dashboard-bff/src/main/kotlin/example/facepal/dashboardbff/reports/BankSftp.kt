package example.facepal.dashboardbff.reports

import example.facepal.dashboardbff.DashboardProperties
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.client.keyverifier.ServerKeyVerifier
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.common.keyprovider.FileKeyPairProvider
import org.apache.sshd.sftp.client.SftpClient
import org.apache.sshd.sftp.client.SftpClientFactory
import org.apache.sshd.sftp.common.SftpConstants
import org.apache.sshd.sftp.common.SftpException
import org.springframework.stereotype.Component
import java.nio.file.Path

/**
 * The bank's own SFTP server, for scheduled reports (RP-F2, ADR-0074). It is the server whose host
 * key the settings name, or none: an unknown key ends the connection before anything is sent. The
 * dashboard signs in with a key the Vault agent renders. A file is written under a temporary name
 * and then renamed, so the bank never picks up half of one; `<name>.sha256` is there before it.
 */
@Component
class BankSftp(props: DashboardProperties) {
    private val p = props.sftp
    val configured: Boolean get() = p.address.isNotBlank()

    fun put(name: String, bytes: ByteArray, sha256: String) {
        check(configured) { "no SFTP server is configured" }
        val expected = PublicKeyEntry.parsePublicKeyEntry(p.hostKey).resolvePublicKey(null, null, PublicKeyEntryResolver.FAILING)
        SshClient.setUpDefaultClient().use { ssh ->
            ssh.serverKeyVerifier = ServerKeyVerifier { _, _, key -> KeyUtils.compareKeys(expected, key) }
            // Only the key below: never one from this container's home directory, and never a password.
            ssh.keyIdentityProvider = FileKeyPairProvider(Path.of(p.keyFile))
            ssh.userAuthFactories = listOf(UserAuthPublicKeyFactory.INSTANCE)
            ssh.start()
            val (host, port) = p.address.substringBeforeLast(':') to p.address.substringAfterLast(':').toInt()
            ssh.connect(p.user, host, port).verify(p.timeout).session.use { session ->
                session.auth().verify(p.timeout)
                SftpClientFactory.instance().createSftpClient(session).use { sftp ->
                    val dir = p.directory.trimEnd('/').let { if (it.isEmpty() && !p.directory.startsWith("/")) "" else "$it/" }
                    replace(sftp, dir, "$name.sha256", "$sha256  $name\n".toByteArray())
                    replace(sftp, dir, name, bytes)
                }
            }
        }
    }

    private fun replace(sftp: SftpClient, dir: String, name: String, bytes: ByteArray) {
        val temporary = "$dir.$name.part"
        sftp.write(temporary).use { it.write(bytes) }
        // A retry of a file that did arrive: SFTP version 3 does not rename onto an existing one.
        try {
            sftp.remove("$dir$name")
        } catch (e: SftpException) {
            if (e.status != SftpConstants.SSH_FX_NO_SUCH_FILE) throw e
        }
        sftp.rename(temporary, "$dir$name")
    }
}
