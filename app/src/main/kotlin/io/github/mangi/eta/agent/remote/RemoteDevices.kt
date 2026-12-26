package io.github.mangi.eta.agent.remote

import android.app.KeyguardManager
import android.content.Context
import android.util.AtomicFile
import io.github.mangi.eta.agent.device.LocalNetworkPermission
import java.io.File
import java.io.FileNotFoundException
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class RemoteDevice(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val fingerprint: String,
    val enabled: Boolean = false,
    val control: Boolean = false,
    val terminal: Boolean = false,
    val revision: String = UUID.randomUUID().toString(),
) {
    fun validate() {
        require(id.matches(Regex("[a-f0-9]{12}")))
        require(name.length in 1..40 && name.isNotBlank() && name.none { it.isISOControl() || it.category == CharCategory.FORMAT })
        require(isOverlayAddress(host) && port in 1..65535)
        require(fingerprint.startsWith("SHA256:") && fingerprint.length == 50)
        val raw = fingerprint.substringAfter(':')
        require(Base64.getEncoder().withoutPadding().encodeToString(Base64.getDecoder().decode(raw)) == raw)
    }

    companion object {
        fun newId() = UUID.randomUUID().toString().replace("-", "").take(12)

        // Numeric RFC 1918 and carrier-grade NAT ranges only. Never resolve user-supplied DNS.
        fun isOverlayAddress(host: String): Boolean {
            val parts = host.split('.')
            if (parts.size != 4) return false
            val octets = parts.map {
                val n = it.toIntOrNull() ?: return false
                if (n !in 0..255 || n.toString() != it) return false
                n
            }
            return when (octets[0]) {
                10 -> true
                172 -> octets[1] in 16..31
                192 -> octets[1] == 168
                100 -> octets[1] in 64..127
                else -> false
            }
        }
    }
}

internal class RemoteFailure(val code: String) : Exception(code)

internal data class RemoteInfo(val model: String, val android: String, val latencyMs: Long)

/** A single SSH connection and observation sequence per configured device across all conversations. */
internal class RemoteEndpoint(
    val device: RemoteDevice,
    private val scope: CoroutineScope,
    private val connect: suspend (RemoteDevice) -> RemoteConnection,
) {
    private val mutex = Mutex()
    private var link: RemoteConnection? = null
    private var expiry: Job? = null
    private var active: Job? = null
    private var revoked = false
    var frame: RemoteFrame? = null
        private set

    fun observed(value: RemoteFrame?) { frame = value }

    @Synchronized
    fun revoke() {
        revoked = true
        active?.cancel()
        expiry?.cancel()
        scope.launch { mutex.withLock { disconnect() } }
    }

    suspend fun <T> useConnection(block: suspend (RemoteConnection) -> T): T = mutex.withLock {
        val job = currentCoroutineContext().job
        synchronized(this) {
            if (revoked) throw RemoteFailure("DEVICE_CHANGED")
            active = job
        }
        expiry?.cancel()
        try {
            job.ensureActive()
            if (link?.connected == false) disconnect()
            val session = link ?: connect(device).also { link = it }
            job.ensureActive()
            block(session)
        } catch (e: Exception) {
            if (e !is RemoteFailure || e.code !in setOf("STALE_OBSERVATION", "INVALID_ARGUMENT")) {
                disconnect()
            }
            throw e
        } finally {
            synchronized(this) { active = null }
            if (link != null) {
                expiry = scope.launch {
                    delay(90_000)
                    mutex.withLock { disconnect() }
                }
            }
        }
    }

    private suspend fun disconnect() {
        frame = null
        val previous = link
        link = null
        withContext(NonCancellable) { runCatching { previous?.close() } }
    }
}

/** Only called from IO workers. No profile, authorization or host pin is part of Eta backups. */
internal object RemoteDevices {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val endpoints = mutableMapOf<String, RemoteEndpoint>()
    private var profiles: List<RemoteDevice>? = null

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "remote-devices.json"))

    @Synchronized
    fun all(context: Context): List<RemoteDevice> {
        profiles?.let { return it }
        val saved = try {
            Json.decodeFromString<List<RemoteDevice>>(file(context).readFully().decodeToString())
        } catch (_: FileNotFoundException) {
            emptyList()
        }
        saved.forEach { it.validate() }
        return saved.also { profiles = it }
    }

    @Synchronized
    fun authorizedKey(context: Context, device: RemoteDevice): String {
        // Serialize generation with removal so a late clipboard request cannot recreate a deleted key.
        if (device !in all(context)) throw RemoteFailure("DEVICE_CHANGED")
        return RemoteIdentity.get(device.id, create = true).authorizedKey(device.id)
    }

    @Synchronized
    fun update(context: Context, original: RemoteDevice?, replacement: RemoteDevice?) {
        val old = all(context)
        if (original != null) require(original in old)
        val updated = old.filterNot { it == original }.toMutableList()
        if (replacement != null) {
            replacement.validate()
            require(original == null || original.id == replacement.id && original.fingerprint == replacement.fingerprint)
            require(updated.none {
                it.id == replacement.id || it.name.equals(replacement.name, ignoreCase = true) ||
                    it.host == replacement.host && it.port == replacement.port || it.fingerprint == replacement.fingerprint
            })
            updated.add(if (original == null) updated.size else old.indexOf(original),
                replacement.copy(revision = UUID.randomUUID().toString()))
        }
        if (original != null && replacement == null) {
            // If key removal fails, retain the profile so revocation can be retried.
            endpoints.remove(original.id)?.revoke()
            RemoteIdentity.delete(original.id)
        }
        val target = file(context)
        val output = target.startWrite()
        try {
            output.write(Json.encodeToString(updated.toList()).encodeToByteArray())
            target.finishWrite(output)
        } catch (failure: Exception) {
            target.failWrite(output)
            throw failure
        }
        profiles = updated.toList()
        if (original != null) endpoints.remove(original.id)?.revoke()
    }

    @Synchronized
    fun endpoint(context: Context, device: RemoteDevice): RemoteEndpoint {
        if (!device.enabled || device !in all(context)) throw RemoteFailure("DEVICE_CHANGED")
        if (context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) {
            throw RemoteFailure("CONTROLLER_LOCKED")
        }
        if (LocalNetworkPermission.accessState(context) == LocalNetworkPermission.AccessState.DENIED) {
            throw RemoteFailure("LOCAL_NETWORK_DENIED")
        }
        return endpoints.getOrPut(device.id) { RemoteEndpoint(device, scope, ::openRemoteConnection) }
    }
}
