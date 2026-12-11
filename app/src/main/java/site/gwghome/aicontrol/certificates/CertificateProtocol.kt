package site.gwghome.aicontrol.certificates

import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.ExtensionsGenerator
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder
import org.bouncycastle.util.io.pem.PemObject
import org.bouncycastle.util.io.pem.PemReader
import org.bouncycastle.util.io.pem.PemWriter
import java.io.StringReader
import java.io.StringWriter
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Locale
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal class CertificateProblem(val code: String) : Exception(code)

internal data class CertificateSettings(
    val hubUrl: String = "",
    val token: String = "",
    val subdomain: String = "",
) {
    val enabled: Boolean get() = hubUrl.isNotEmpty()

    fun validated(previousToken: String = ""): CertificateSettings {
        val url = hubUrl.trim().trimEnd('/')
        val label = subdomain.trim().lowercase(Locale.US)
        if (url.isEmpty() && label.isEmpty()) return CertificateSettings()
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null || uri.scheme != "https" || uri.host.isNullOrEmpty() ||
            uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            uri.rawPath !in listOf("", "/") || (uri.port != -1 && uri.port !in 1..65535)
        ) throw CertificateProblem("invalid_hub_url")
        CertificateProtocol.validateLabel(label)
        val credential = token.ifEmpty { previousToken }
        if (credential.isEmpty() || credential.length > 1024 || credential.any { it.code !in 33..126 }) {
            throw CertificateProblem("invalid_token")
        }
        return CertificateSettings(url, credential, label)
    }
}

internal data class Ipv6Candidate(
    val address: Inet6Address,
    val prefixLength: Int,
    val scope: Int,
    val flags: Int,
    val priority: Int = 0,
)

internal data class CertificateIdentity(val address: Inet6Address, val deviceId: String) {
    val iid: String get() = address.address.copyOfRange(8, 16).toList().chunked(2).joinToString(":") {
        "%02x%02x".format(Locale.US, it[0].toInt() and 255, it[1].toInt() and 255)
    }
}

internal data class CertificateMaterial(
    val context: SSLContext,
    val chain: List<X509Certificate>,
    val domain: String,
    val version: String,
) {
    val leaf: X509Certificate get() = chain.first()
}

/** Platform-independent protocol checks; the provider is never installed globally. */
internal object CertificateProtocol {
    val provider = BouncyCastleProvider()

    fun validateLabel(value: String) {
        if (value.isEmpty() || value.length > 63 || value.first() == '-' || value.last() == '-' ||
            value.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' }
        ) throw CertificateProblem("invalid_subdomain")
    }

    fun fullDomain(label: String, base: String): String {
        validateLabel(label)
        if (base.length > 189 || !base.contains('.')) throw CertificateProblem("invalid_base_domain")
        try {
            base.split('.').forEach(::validateLabel)
        } catch (_: CertificateProblem) {
            throw CertificateProblem("invalid_base_domain")
        }
        return "$label.$base"
    }

    fun stable(candidate: Ipv6Candidate): Boolean =
        candidate.prefixLength == 64 && candidate.scope == 0 &&
            candidate.address.address[0].toInt() and 0xe0 == 0x20 &&
            // Linux IFA_F_TEMPORARY, DADFAILED, DEPRECATED and TENTATIVE.
            candidate.flags and (0x01 or 0x08 or 0x20 or 0x40) == 0

    fun identity(
        prefixText: String?,
        hubAddressText: String?,
        hubDeviceId: String?,
        ownId: String,
        candidates: List<Ipv6Candidate>,
        previousAddress: String?,
    ): CertificateIdentity {
        if (prefixText == null) throw CertificateProblem("hub_network_unavailable")
        if (!prefixText.endsWith("/64")) throw CertificateProblem("unsupported_prefix")
        val prefix = ipv6(prefixText.removeSuffix("/64"))
            ?: throw CertificateProblem("invalid_prefix")
        if (prefix.address[0].toInt() and 0xe0 != 0x20) throw CertificateProblem("invalid_prefix")
        val eligible = candidates.filter {
            stable(it) && it.address.address.copyOfRange(0, 8).contentEquals(prefix.address.copyOfRange(0, 8))
        }.sortedWith(compareBy({ it.priority }, { it.address.hostAddress }))
        val hub = hubAddressText?.let(::ipv6)
        val selected = eligible.firstOrNull { it.address == hub }
            ?: eligible.firstOrNull { it.address.hostAddress == previousAddress }
            ?: eligible.firstOrNull()
            ?: throw CertificateProblem("same_network_stable_ipv6_required")
        val device = if (selected.address == hub) hubDeviceId else ownId
        if (device.isNullOrEmpty() || device.length > 96 ||
            device.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it !in "-_" }
        ) throw CertificateProblem("invalid_hub_identity")
        return CertificateIdentity(selected.address, device)
    }

    private fun ipv6(value: String): Inet6Address? =
        if (':' !in value || '%' in value) null else
            runCatching { InetAddress.getByName(value) as? Inet6Address }.getOrNull()

    fun generateKey(): KeyPair = KeyPairGenerator.getInstance("EC", provider).apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    fun csr(domain: String, key: KeyPair): String {
        val extensions = ExtensionsGenerator().apply {
            addExtension(Extension.subjectAlternativeName, false, GeneralNames(GeneralName(GeneralName.dNSName, domain)))
        }.generate()
        val request = JcaPKCS10CertificationRequestBuilder(X500Name("CN=$domain"), key.public)
            .addAttribute(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest, extensions)
            .build(JcaContentSignerBuilder("SHA256withECDSA").setProvider(provider).build(key.private))
        return StringWriter().also { out ->
            PemWriter(out).use { it.writeObject(PemObject("CERTIFICATE REQUEST", request.encoded)) }
        }.toString()
    }

    fun chainVersion(chain: List<X509Certificate>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        chain.forEach {
            val der = it.encoded
            digest.update(ByteBuffer.allocate(4).putInt(der.size).array())
            digest.update(der)
        }
        return "sha256:" + digest.digest().joinToString("") { "%02x".format(Locale.US, it.toInt() and 255) }
    }

    fun material(
        chainPem: String,
        domain: String,
        key: KeyPair,
        version: String,
        trust: X509TrustManager = systemTrust(),
    ): CertificateMaterial {
        if (chainPem.length > 64 * 1024) throw CertificateProblem("invalid_chain")
        val factory = CertificateFactory.getInstance("X.509")
        // Android providers may stop after the first certificate in a PEM bundle.
        val chain = PemReader(StringReader(chainPem)).use { reader ->
            generateSequence { reader.readPemObject() }.map { pem ->
                if (pem.type != "CERTIFICATE") throw CertificateProblem("invalid_chain")
                factory.generateCertificate(pem.content.inputStream()) as X509Certificate
            }.toList()
        }
        if (chain.isEmpty() || chain.size > 8) throw CertificateProblem("invalid_chain")
        val leaf = chain.first()
        chain.forEach { it.checkValidity() }
        if (!leaf.publicKey.encoded.contentEquals(key.public.encoded)) throw CertificateProblem("certificate_key_mismatch")
        if (leaf.subjectAlternativeNames?.any { it[0] == 2 && it[1] == domain } != true) {
            throw CertificateProblem("certificate_domain_mismatch")
        }
        if (chainVersion(chain) != version) throw CertificateProblem("certificate_version_mismatch")
        trust.checkServerTrusted(chain.toTypedArray(), "ECDHE_ECDSA")
        val password = CharArray(0)
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, password)
            setKeyEntry("control", key.private, password, chain.toTypedArray())
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(store, password)
        }.keyManagers
        val context = SSLContext.getInstance("TLS").apply { init(managers, null, null) }
        return CertificateMaterial(context, chain, domain, version)
    }

    private fun systemTrust(): X509TrustManager = TrustManagerFactory
        .getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        .trustManagers.filterIsInstance<X509TrustManager>().single()
}
