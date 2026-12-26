package io.github.mangi.eta.agent.remote

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.AuthHandler
import org.connectbot.sshlib.AuthPublicKey
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.KeyboardInteractiveCallback
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshClientConfig
import org.connectbot.sshlib.SshSigning

internal class RemoteIdentity private constructor(private val pair: KeyPair) : AuthHandler {
    private val publicKey = SshSigning.encodePublicKey(pair)

    fun authorizedKey(id: String): String =
        "${publicKey.algorithmName} ${Base64.getEncoder().encodeToString(publicKey.publicKeyBlob)} eta-$id"

    override suspend fun onPublicKeysNeeded() = listOf(publicKey)
    override suspend fun onSignatureRequest(key: AuthPublicKey, dataToSign: ByteArray): ByteArray? =
        if (key == publicKey) SshSigning.signWithKeyPair(key.algorithmName, pair, dataToSign) else null

    override suspend fun onPasswordNeeded(): String? = null
    override suspend fun onKeyboardInteractivePrompt(
        name: String, instruction: String, prompts: List<KeyboardInteractiveCallback.Prompt>,
    ): List<String>? = null

    companion object {
        private const val PROVIDER = "AndroidKeyStore"
        private fun store() = KeyStore.getInstance(PROVIDER).apply { load(null) }
        private fun alias(id: String) = "eta.remote.$id"

        @Synchronized
        fun get(id: String, create: Boolean = false): RemoteIdentity {
            val name = alias(id)
            val key = store().getEntry(name, null) as? KeyStore.PrivateKeyEntry
            if (key != null) return RemoteIdentity(KeyPair(key.certificate.publicKey, key.privateKey))
            if (!create) throw RemoteFailure("KEY_MISSING")
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
            generator.initialize(
                KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setUnlockedDeviceRequired(true)
                    .build(),
            )
            return RemoteIdentity(generator.generateKeyPair())
        }

        @Synchronized
        fun delete(id: String) = store().deleteEntry(alias(id))
    }
}

internal class PinnedHost(private val expected: String) : HostKeyVerifier {
    @Volatile var rejected = false
        private set

    override suspend fun verify(key: PublicKey): Boolean {
        val sha = MessageDigest.getInstance("SHA-256").digest(key.encoded)
        val actual = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(sha)
        if (key.type != "ssh-ed25519" || actual != expected) rejected = true
        return !rejected
    }
}

internal data class RemoteOutput(
    val exit: Int,
    val stdout: ByteArray,
    val stderr: ByteArray = byteArrayOf(),
    val stdoutTruncated: Boolean = false,
    val stderrTruncated: Boolean = false,
) {
    fun checked(): ByteArray {
        if (exit != 0) throw RemoteFailure("REMOTE_EXEC_FAILED")
        if (stdoutTruncated) throw RemoteFailure("OUTPUT_TOO_LARGE")
        return stdout
    }
}

internal interface RemoteConnection {
    val connected: Boolean
    suspend fun execute(command: String, limit: Int = 48 * 1024): RemoteOutput
    suspend fun close()
}

internal suspend fun openRemoteConnection(device: RemoteDevice): RemoteConnection {
    device.validate()
    val address = InetAddress.getByName(device.host)
    if (NetworkInterface.getByInetAddress(address) != null) throw RemoteFailure("LOCAL_ADDRESS")
    val identity = RemoteIdentity.get(device.id)
    val verifier = PinnedHost(device.fingerprint)
    val client = SshClient(SshClientConfig {
        host = device.host
        port = device.port
        hostKeyAlgorithms = "ssh-ed25519"
        hostKeyVerifier = verifier
        autoDisconnectOnLastChannelClose = false
        keepAliveIntervalMs = 15_000
        handshakeTimeoutMs = 5_000
        disconnectTimeoutMs = 1_000
    })
    try {
        val connection = SshConnection(client)
        withTimeout(9_000) {
            if (client.connect() !is ConnectResult.Success) {
                throw RemoteFailure(if (verifier.rejected) "HOST_KEY_MISMATCH" else "CONNECT_FAILED")
            }
            if (client.authenticate("root", identity) !is AuthResult.Success) throw RemoteFailure("AUTH_FAILED")
            val uid = connection.execute("/system/bin/id -u", 32).checked().decodeToString().trim()
            if (uid != "0") throw RemoteFailure("ROOT_REQUIRED")
        }
        return connection
    } catch (e: Exception) {
        withContext(NonCancellable) { runCatching { client.disconnect() } }
        throw e
    }
}

private class SshConnection(private val client: SshClient) : RemoteConnection {
    override val connected get() = client.isAuthenticated

    override suspend fun execute(command: String, limit: Int): RemoteOutput = coroutineScope {
        val channel = client.openSession() ?: throw RemoteFailure("CHANNEL_CLOSED")
        try {
            val out = async { collectOutput(channel.stdout, limit) }
            val err = async { collectOutput(channel.stderr, 16 * 1024) }
            currentCoroutineContext().ensureActive()
            if (!channel.requestExec(command)) throw RemoteFailure("EXEC_REJECTED")
            if (channel.isOpen) channel.sendEof()
            val stdout = out.await()
            val stderr = err.await()
            val exit = channel.exitInfo.await() as? SessionExit.Status ?: throw RemoteFailure("EXIT_UNKNOWN")
            RemoteOutput(exit.code.toInt(), stdout.first, stderr.first, stdout.second, stderr.second)
        } finally {
            channel.close()
        }
    }

    override suspend fun close() = client.disconnect()
}

// Keep draining both streams after reaching the cap so the SSH window cannot stall.
internal suspend fun collectOutput(stream: ReceiveChannel<ByteArray>, limit: Int): Pair<ByteArray, Boolean> {
    val result = ByteArrayOutputStream()
    var truncated = false
    for (chunk in stream) {
        val count = minOf(chunk.size, limit - result.size())
        if (count < chunk.size) truncated = true
        result.write(chunk, 0, count)
    }
    return result.toByteArray() to truncated
}
