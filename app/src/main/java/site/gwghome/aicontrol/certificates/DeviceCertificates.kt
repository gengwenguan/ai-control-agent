package site.gwghome.aicontrol.certificates

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.util.Base64
import android.system.Os
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import site.gwghome.aicontrol.server.ControlHttpServer
import site.gwghome.aicontrol.server.ControlHttpsServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet6Address
import java.net.URL
import java.security.KeyFactory
import java.security.KeyPair
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

internal data class CertificateStatus(
    val state: String = "idle",
    val baseDomain: String = "",
    val domain: String = "",
    val ipv6: String = "",
    val error: String? = null,
    val managementError: String? = null,
    val retryAtEpoch: Long = 0,
)

internal object CertificateStatusMapper {
    private val TRANSIENT_BACKOFF_SECONDS = longArrayOf(5L, 15L, 30L, 60L)

    fun publicState(listenerActive: Boolean, syncState: String): String =
        if (listenerActive) "ready" else syncState

    fun transientRetryDelaySeconds(consecutiveFailures: Int): Long {
        val index = (consecutiveFailures - 1).coerceIn(0, TRANSIENT_BACKOFF_SECONDS.lastIndex)
        return TRANSIENT_BACKOFF_SECONDS[index]
    }
}

/** One background client per app process. Settings and private key never enter the public control API. */
internal class DeviceCertificates private constructor(context: Context) {
    private val app = context.applicationContext
    private val network = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val directory = File(app.filesDir, "device-certificates")
    private val stateFile = AtomicFile(File(directory, "state.json"))
    private val keyFile = AtomicFile(File(directory, "key.json"))
    private val lock = Any()
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "control-csr-sync").apply { isDaemon = true }
    }
    private var saved = runCatching { read(stateFile) }.getOrElse { JSONObject() }
    @Volatile var settings = settings(saved)
        private set
    @Volatile var status = CertificateStatus(
        if (settings.enabled) "pending" else "idle",
        saved.optString("base_domain"),
    )
        private set
    private var generation = 0L
    private var blockedGeneration: Long? = null
    private var transientFailureCount = 0
    private var lastObservedAddresses: List<String> = emptyList()
    private var lastSavedSerialized: String = saved.toString()
    private var pending: ScheduledFuture<*>? = null
    private var server: ControlHttpServer? = null
    private var https: ControlHttpsServer? = null
    private var callbackRegistered = false
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = wake(debounced = true)
        override fun onLost(network: Network) = wake(debounced = true)
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val addresses = linkProperties.linkAddresses
                .mapNotNull { it.address?.hostAddress?.substringBefore('%') }
                .filter { it.contains(':') && !it.startsWith("fe80", ignoreCase = true) }
                .sorted()
            val changed = synchronized(lock) {
                if (addresses == lastObservedAddresses) {
                    false
                } else {
                    lastObservedAddresses = addresses
                    true
                }
            }
            if (changed) {
                wake(debounced = true, addressesChanged = true)
            }
        }
    }

    fun attach(control: ControlHttpServer) {
        synchronized(lock) {
            server = control
            generation++
            blockedGeneration = null
            if (!callbackRegistered) {
                callbackRegistered = runCatching {
                    network.registerNetworkCallback(
                        NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
                        callback,
                    )
                    true
                }.getOrDefault(false)
            }
            schedule(0)
        }
    }

    fun detach() {
        synchronized(lock) {
            generation++
            pending?.cancel(false)
            pending = null
            stopHttps()
            server = null
            if (callbackRegistered) runCatching { network.unregisterNetworkCallback(callback) }
            callbackRegistered = false
        }
    }

    fun configure(input: CertificateSettings, completion: (String?) -> Unit) {
        worker.execute {
            val error = try {
                synchronized(lock) {
                    val next = input.validated(settings.token)
                    val updated = JSONObject(saved.toString())
                    updated.put("hub_url", next.hubUrl).put("token", next.token).put("subdomain", next.subdomain)
                    if (next.hubUrl != settings.hubUrl) {
                        updated.remove("base_domain")
                        updated.remove("registration")
                    }
                    if (!updated.has("own_device_id")) updated.put("own_device_id", "phone-${UUID.randomUUID()}")
                    write(stateFile, updated)
                    if (next.hubUrl != settings.hubUrl || next.subdomain != settings.subdomain || !next.enabled) {
                        stopHttps()
                    }
                    saved = updated
                    settings = next
                    generation++
                    blockedGeneration = null
                    transientFailureCount = 0
                    status = CertificateStatus(if (next.enabled) "pending" else "idle", updated.optString("base_domain"))
                    schedule(0)
                }
                null
            } catch (problem: CertificateProblem) {
                problem.code
            } catch (_: Exception) {
                "state_save_failed"
            }
            Handler(Looper.getMainLooper()).post { completion(error) }
        }
    }

    fun publicStatus(): JSONObject = synchronized(lock) {
        val usable = https?.usable == true
        JSONObject()
            .put("enabled", settings.enabled)
            .put("active", usable)
            .put("port", ControlHttpsServer.PORT)
            .put("state", CertificateStatusMapper.publicState(usable, status.state))
            .put("syncState", status.state)
    }

    val active: Boolean get() = synchronized(lock) { https?.usable == true }

    val activeControlUrl: String? get() = synchronized(lock) {
        https?.takeIf { it.usable }?.let { "https://${it.material.domain}:${ControlHttpsServer.PORT}" }
    }

    private fun wake(debounced: Boolean = false, addressesChanged: Boolean = true) = synchronized(lock) {
        if (server != null && settings.enabled && blockedGeneration != generation) {
            if (addressesChanged) {
                transientFailureCount = 0
            }
            schedule(if (debounced) 2L else 0L)
        }
    }

    /** Call with lock held. Pending events take priority over the next periodic renewal check. */
    private fun schedule(seconds: Long) {
        pending?.cancel(false)
        pending = null
        if (server != null && settings.enabled) pending = worker.schedule(::synchronize, seconds, TimeUnit.SECONDS)
    }

    private fun synchronize() {
        var current: JSONObject
        val config: CertificateSettings
        val revision: Long
        synchronized(lock) {
            pending = null
            if (https != null && https?.usable != true) {
                stopHttps()
            }
            if (server == null || !settings.enabled || blockedGeneration == generation) return
            current = JSONObject(saved.toString())
            config = settings
            revision = generation
        }
        var retry = 60L
        var transientFailure = false
        var observed = status.copy(state = "pending", error = null, managementError = null, retryAtEpoch = 0)
        try {
            config.validated()
            val key = localKey()
            // Restore before contacting Hub so a Hub outage does not disable a valid local certificate.
            if (current.optString("certificate_hub") == config.hubUrl &&
                current.optString("certificate_label") == config.subdomain &&
                current.optString("chain_pem").isNotEmpty()
            ) {
                synchronized(lock) {
                    if (generation == revision && https?.usable != true) {
                        runCatching {
                            val material = CertificateProtocol.material(
                                current.getString("chain_pem"), current.getString("certificate_domain"),
                                key, current.getString("cached_version"),
                            )
                            install(material)
                            server?.moq?.install(material, key.private)
                            current.put("installed_version", material.version)
                            current.put("installed_domain", current.getString("certificate_domain"))
                            current.put("last_installation", installation(material.version, true, null))
                            observed = observed.copy(domain = current.getString("certificate_domain"))
                        }
                    }
                }
            }
            val info = request(config, "/api/v1/device-services/info", null)
            if (info.optInt("protocol_version") != 1) throw CertificateProblem("unsupported_protocol")
            val base = info.getString("base_domain").lowercase(Locale.US)
            val domain = CertificateProtocol.fullDomain(config.subdomain, base)
            current.put("base_domain", base)
            observed = observed.copy(baseDomain = base, domain = domain)
            synchronized(lock) {
                if (generation == revision && current.optString("certificate_domain") != domain) {
                    stopHttps()
                }
            }
            val identity = CertificateProtocol.identity(
                info.stringOrNull("ipv6_prefix"), info.stringOrNull("hub_ipv6"), info.stringOrNull("hub_device_id"),
                current.getString("own_device_id"), addresses(), current.stringOrNull("selected_ipv6"),
            )
            current.put("selected_ipv6", identity.address.hostAddress)
            observed = observed.copy(ipv6 = identity.address.hostAddress ?: "")
            var registration = current.optJSONObject("registration") ?: JSONObject()
            if (registration.optString("hub_url") != config.hubUrl ||
                registration.optString("device_id") != identity.deviceId
            ) registration = JSONObject().put("hub_url", config.hubUrl).put("device_id", identity.deviceId)
            current.put("registration", registration)
            val installed = synchronized(lock) {
                if (generation == revision && https?.usable == true && current.optString("installed_domain") == domain) {
                    current.stringOrNull("installed_version")
                } else null
            }
            val body = JSONObject().put("protocol_version", 1).put("device_id", identity.deviceId)
                .put("service_id", "ai-control").put("domain", domain).put("ipv6_iid", identity.iid)
                .put("csr_pem", CertificateProtocol.csr(domain, key))
                .put("registration_revision", registration.opt("revision") ?: JSONObject.NULL)
                .put("installed_version", installed ?: JSONObject.NULL)
                .put("last_installation", current.optJSONObject("last_installation") ?: JSONObject.NULL)
            val response = request(config, "/api/v1/device-services/sync", body)
            if (response.optString("error") == "revision_conflict" && response.has("registration_revision")) {
                registration.put("revision", response.getLong("registration_revision"))
                observed = observed.copy(error = "revision_refreshed")
                retry = 30
            } else {
                if (response.has("error")) throw CertificateProblem("hub_http_409")
                if (response.optInt("protocol_version") != 1 || response.optString("domain") != domain) {
                    throw CertificateProblem("invalid_hub_response")
                }
                registration.put("revision", response.getLong("registration_revision")).put("domain", domain)
                retry = response.optLong("retry_after_seconds", 60).coerceIn(30, 86_400)
                val certificate = response.getJSONObject("certificate")
                val management = response.optJSONObject("management")
                observed = observed.copy(
                    managementError = management?.stringOrNull("error") ?: certificate.stringOrNull("error"),
                    retryAtEpoch = management?.optLong("retry_at_epoch") ?: 0,
                )
                if (certificate.optString("state") == "ready") {
                    val version = certificate.getString("version")
                    if (certificate.optBoolean("changed")) {
                        val chain = certificate.getString("chain_pem")
                        val material = try {
                            CertificateProtocol.material(chain, domain, key, version)
                        } catch (_: Exception) {
                            current.put("last_installation", installation(version, false, "certificate_validation_failed"))
                            throw CertificateProblem("certificate_validation_failed")
                        }
                        synchronized(lock) {
                            if (generation != revision || server == null) return
                            val previous = https
                            val previousMaterial = previous?.material
                            try {
                                install(material)
                                val candidate = JSONObject(current.toString())
                                    .put("chain_pem", chain).put("cached_version", version)
                                    .put("certificate_domain", domain).put("certificate_hub", config.hubUrl)
                                    .put("certificate_label", config.subdomain)
                                    .put("installed_version", version).put("installed_domain", domain)
                                    .put("last_installation", installation(version, true, null))
                                write(stateFile, candidate)
                                server?.moq?.install(material, key.private)
                                current = candidate
                                observed = observed.copy(state = "ready")
                                retry = 1 // Report the actual installation.
                            } catch (_: Exception) {
                                // Failed activation or persistence must retain both the old cache and live context.
                                if (previous?.isAlive == true && previousMaterial != null) {
                                    previous.material = previousMaterial
                                    https = previous
                                } else {
                                    stopHttps()
                                }
                                current.put("last_installation", installation(version, false, "tls_install_failed"))
                                throw CertificateProblem("tls_install_failed")
                            }
                        }
                    } else if (installed == version) {
                        observed = observed.copy(state = "ready")
                        synchronized(lock) {
                            if (generation == revision) https?.material?.let { server?.moq?.install(it, key.private) }
                        }
                    } else {
                        current.remove("installed_version")
                        retry = 30
                    }
                }
            }
        } catch (problem: CertificateProblem) {
            val mappedState = when (problem.code) {
                "hub_http_401" -> "authorization_required"
                "hub_network_unavailable", "same_network_stable_ipv6_required" -> {
                    transientFailure = true
                    "waiting_network"
                }
                else -> "error"
            }
            observed = observed.copy(state = mappedState, error = problem.code)
        } catch (_: Exception) {
            transientFailure = true
            observed = observed.copy(state = "error", error = "sync_failed")
        }
        synchronized(lock) {
            if (generation != revision || server == null) return
            if (transientFailure) {
                transientFailureCount++
                retry = minOf(retry, CertificateStatusMapper.transientRetryDelaySeconds(transientFailureCount))
            } else {
                transientFailureCount = 0
            }
            status = observed
            try {
                val serialized = current.toString()
                if (serialized != lastSavedSerialized) {
                    write(stateFile, current)
                    lastSavedSerialized = serialized
                }
                saved = current
            } catch (_: Exception) {
                status = observed.copy(state = "error", error = "state_save_failed")
            }
            if (https != null && https?.usable != true) {
                stopHttps()
            }
            if (observed.state == "authorization_required") blockedGeneration = revision
            val expiry = https?.material?.leaf?.notAfter?.time
            if (expiry != null) retry = minOf(retry, ((expiry - System.currentTimeMillis()) / 1000).coerceAtLeast(1))
            // Even with rejected credentials, wake once at expiry to close the old listener.
            if (pending == null && (blockedGeneration != revision || expiry != null)) {
                schedule(if (blockedGeneration == revision) {
                    ((expiry!! - System.currentTimeMillis()) / 1000).coerceAtLeast(1)
                } else retry)
            }
        }
    }

    private fun stopHttps() {
        server?.moq?.stop()
        https?.stop()
        https = null
    }

    private fun install(material: CertificateMaterial) {
        val existing = https
        if (existing?.isAlive == true) {
            existing.material = material
        } else {
            existing?.stop()
            https = ControlHttpsServer(requireNotNull(server), material).also {
                try {
                    it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
                } catch (error: Exception) {
                    it.stop()
                    throw error
                }
            }
        }
    }

    @Suppress("DEPRECATION") // Available on API 22; callbacks trigger reads without polling interfaces.
    private fun addresses(): List<Ipv6Candidate> = network.allNetworks.flatMap { net ->
        val capabilities = network.getNetworkCapabilities(net) ?: return@flatMap emptyList()
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@flatMap emptyList()
        val priority = when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
            else -> 2
        }
        network.getLinkProperties(net)?.linkAddresses.orEmpty().mapNotNull { link ->
            val address = link.address as? Inet6Address ?: return@mapNotNull null
            Ipv6Candidate(address, link.prefixLength, link.scope, link.flags, priority)
        }
    }

    private fun localKey(): KeyPair {
        val factory = KeyFactory.getInstance("EC", CertificateProtocol.provider)
        val data = read(keyFile)
        if (data.has("private")) {
            val key = KeyPair(
                factory.generatePublic(X509EncodedKeySpec(Base64.decode(data.getString("public"), Base64.NO_WRAP))),
                factory.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(data.getString("private"), Base64.NO_WRAP))),
            )
            val probe = byteArrayOf(1, 2, 3)
            val signer = Signature.getInstance("SHA256withECDSA", CertificateProtocol.provider)
            signer.initSign(key.private)
            signer.update(probe)
            val signature = signer.sign()
            signer.initVerify(key.public)
            signer.update(probe)
            if (!signer.verify(signature)) throw CertificateProblem("invalid_local_key")
            return key
        }
        return CertificateProtocol.generateKey().also { key ->
            write(keyFile, JSONObject()
                .put("private", Base64.encodeToString(key.private.encoded, Base64.NO_WRAP))
                .put("public", Base64.encodeToString(key.public.encoded, Base64.NO_WRAP)))
        }
    }

    private fun request(config: CertificateSettings, path: String, body: JSONObject?): JSONObject {
        val connection = URL(config.hubUrl + path).openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("Authorization", "Bearer ${config.token}")
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val code = connection.responseCode
            if (code !in listOf(200, 202, 409)) throw CertificateProblem("hub_http_$code")
            val stream = if (code == 409) connection.errorStream else connection.inputStream
            val output = ByteArrayOutputStream()
            (stream ?: throw CertificateProblem("invalid_hub_response")).use {
                val buffer = ByteArray(4096)
                while (true) {
                    val count = it.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > 128 * 1024) throw CertificateProblem("hub_response_too_large")
                    output.write(buffer, 0, count)
                }
            }
            return JSONObject(output.toString("UTF-8"))
        } finally {
            connection.disconnect()
        }
    }

    private fun read(file: AtomicFile): JSONObject = try {
        JSONObject(file.openRead().use { it.readBytes().toString(Charsets.UTF_8) })
    } catch (_: java.io.FileNotFoundException) {
        JSONObject()
    }

    private fun write(file: AtomicFile, value: JSONObject) {
        directory.mkdirs()
        Os.chmod(directory.path, 0x1c0) // 0700
        val stream = file.startWrite()
        try {
            Os.fchmod(stream.fd, 0x180) // 0600
            stream.write(value.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    private fun settings(value: JSONObject) = CertificateSettings(
        value.optString("hub_url"), value.optString("token"), value.optString("subdomain"),
    )

    private fun installation(version: String, ok: Boolean, error: String?): JSONObject =
        JSONObject().put("attempted_version", version).put("ok", ok).put("error_code", error ?: JSONObject.NULL)

    private fun JSONObject.stringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

    companion object {
        @Volatile private var instance: DeviceCertificates? = null
        fun get(context: Context): DeviceCertificates = instance ?: synchronized(this) {
            instance ?: DeviceCertificates(context).also { instance = it }
        }
    }
}
