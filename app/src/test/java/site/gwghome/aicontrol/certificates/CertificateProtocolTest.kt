package site.gwghome.aicontrol.certificates

import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.Extensions
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder
import org.bouncycastle.pkcs.PKCS10CertificationRequest
import org.bouncycastle.util.io.pem.PemObject
import org.bouncycastle.util.io.pem.PemReader
import org.bouncycastle.util.io.pem.PemWriter
import org.junit.Assert.*
import org.junit.Test
import java.io.StringWriter
import java.math.BigInteger
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class CertificateProtocolTest {
    @Test fun threeFieldsNormalizeAndPreserveSavedToken() {
        assertEquals(CertificateSettings("https://hub.example.com:8443", "certificate-secret", "phone-02"),
            CertificateSettings(" https://hub.example.com:8443/ ", "", " Phone-02 ").validated("certificate-secret"))
        assertEquals(CertificateSettings(), CertificateSettings().validated("certificate-secret"))
    }

    @Test fun hubMustBeHttpsOriginAndCredentialMustBeDedicatedInput() {
        listOf("http://hub.example.com", "https://hub.example.com/api", "https://user@hub.example.com",
            "https://hub.example.com/?token=x", "https://hub.example.com/#x", "https://hub.example.com:70000")
            .forEach { url -> problem("invalid_hub_url") { CertificateSettings(url, "token", "phone").validated() } }
        problem("invalid_token") { CertificateSettings("https://hub.example.com", "", "phone").validated() }
        problem("invalid_token") { CertificateSettings("https://hub.example.com", "a\nb", "phone").validated() }
    }

    @Test fun fullDomainUsesInfoBaseAndRejectsFullUrlAsLabel() {
        assertEquals("phone-02.example.com", CertificateProtocol.fullDomain("phone-02", "example.com"))
        listOf("", "-phone", "phone-", "phone.example.com", "https://phone", "手 机", "x".repeat(64))
            .forEach { label -> problem("invalid_subdomain") { CertificateProtocol.fullDomain(label, "example.com") } }
        problem("invalid_base_domain") { CertificateProtocol.fullDomain("phone", "example") }
        problem("invalid_base_domain") { CertificateProtocol.fullDomain("phone", "example..com") }
    }

    @Test fun stableIpv6RejectsPrivacyDadDeprecatedAndWrongScope() {
        val valid = candidate("2001:db8:1234:5678::101")
        assertTrue(CertificateProtocol.stable(valid))
        listOf(0x01, 0x08, 0x20, 0x40, 0x44).forEach {
            assertFalse(CertificateProtocol.stable(valid.copy(flags = it)))
        }
        assertFalse(CertificateProtocol.stable(valid.copy(prefixLength = 56)))
        assertFalse(CertificateProtocol.stable(valid.copy(scope = 0x20)))
        assertFalse(CertificateProtocol.stable(candidate("fe80::101")))
        assertFalse(CertificateProtocol.stable(candidate("fd00::101")))
    }

    @Test fun sameDeviceIdentityRequiresActuallyAssignedHubAddress() {
        val hub = candidate("2001:db8:1234:5678::101", priority = 1)
        val other = candidate("2001:db8:1234:5678::102")
        val identity = CertificateProtocol.identity("2001:db8:1234:5678::/64",
            hub.address.hostAddress, "hub-device", "phone-device", listOf(other, hub), other.address.hostAddress)
        assertEquals(hub.address, identity.address)
        assertEquals("hub-device", identity.deviceId)
        assertEquals("0000:0000:0000:0101", identity.iid)
        val remote = CertificateProtocol.identity("2001:db8:1234:5678::/64",
            hub.address.hostAddress, "hub-device", "phone-device", listOf(other), null)
        assertEquals("phone-device", remote.deviceId)
        assertEquals(other.address, remote.address)
    }

    @Test fun identityKeepsUsableAddressAndRejectsOtherNetworks() {
        val first = candidate("2001:db8:1234:5678::101")
        val previous = candidate("2001:db8:1234:5678::102", priority = 1)
        assertEquals(previous.address, CertificateProtocol.identity("2001:db8:1234:5678::/64",
            null, null, "phone-device", listOf(first, previous), previous.address.hostAddress).address)
        problem("same_network_stable_ipv6_required") {
            CertificateProtocol.identity("2001:db8:aaaa:5678::/64", null, null, "phone-device", listOf(first), null)
        }
        problem("hub_network_unavailable") {
            CertificateProtocol.identity(null, null, null, "phone-device", listOf(first), null)
        }
    }

    @Test fun csrSignatureAndSingleFullSanMatchLocalKey() {
        val key = CertificateProtocol.generateKey()
        val pem = PemReader(CertificateProtocol.csr("phone-02.example.com", key).reader()).use { it.readPemObject() }
        assertEquals("CERTIFICATE REQUEST", pem.type)
        val csr = PKCS10CertificationRequest(pem.content)
        assertTrue(csr.isSignatureValid(JcaContentVerifierProviderBuilder()
            .setProvider(CertificateProtocol.provider).build(key.public)))
        assertArrayEquals(key.public.encoded, csr.subjectPublicKeyInfo.encoded)
        val attributes = csr.getAttributes(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest)
        assertEquals(1, attributes.size)
        val extensions = Extensions.getInstance(attributes.single().attrValues.getObjectAt(0))
        val names = GeneralNames.fromExtensions(extensions, Extension.subjectAlternativeName).names
        assertEquals(1, names.size)
        assertEquals(GeneralName.dNSName, names.single().tagNo)
        assertEquals("phone-02.example.com", names.single().name.toString())
    }

    @Test fun chainAcceptsTrustedMatchingLeafAndCanonicalDerVersion() {
        val fixture = fixture()
        val expected = independentVersion(fixture.chain)
        assertEquals(expected, CertificateProtocol.chainVersion(fixture.chain))
        val material = CertificateProtocol.material(pem(fixture.chain), "phone-02.example.com",
            fixture.key, expected, fixture.trust)
        assertEquals(fixture.chain.first(), material.leaf)
        assertEquals(expected, material.version)
        // Line ending changes do not change DER identity.
        assertEquals(expected, CertificateProtocol.material(pem(fixture.chain).replace("\n", "\r\n"),
            "phone-02.example.com", fixture.key, expected, fixture.trust).version)
    }

    @Test fun chainRejectsWrongKeyDomainVersionAndUntrustedIssuer() {
        val fixture = fixture()
        val chain = pem(fixture.chain)
        val version = independentVersion(fixture.chain)
        problem("certificate_key_mismatch") {
            CertificateProtocol.material(chain, "phone-02.example.com", CertificateProtocol.generateKey(), version, fixture.trust)
        }
        problem("certificate_domain_mismatch") {
            CertificateProtocol.material(chain, "another.example.com", fixture.key, version, fixture.trust)
        }
        problem("certificate_version_mismatch") {
            CertificateProtocol.material(chain, "phone-02.example.com", fixture.key, "sha256:" + "0".repeat(64), fixture.trust)
        }
        val unrelated = fixture()
        try {
            CertificateProtocol.material(chain, "phone-02.example.com", fixture.key, version, unrelated.trust)
            fail("unrelated trust anchor accepted")
        } catch (_: CertificateException) {
        }
    }

    @Test fun chainRejectsExpiredLeaf() {
        val fixture = fixture(expired = true)
        try {
            CertificateProtocol.material(pem(fixture.chain), "phone-02.example.com", fixture.key,
                independentVersion(fixture.chain), fixture.trust)
            fail("expired leaf accepted")
        } catch (_: java.security.cert.CertificateExpiredException) {
        }
    }

    @Test fun pemBundlePassesEveryCertificateInOrderToTrustManager() {
        val fixture = fixture()
        var checked: List<X509Certificate>? = null
        val recordingTrust = object : X509TrustManager {
            override fun getAcceptedIssuers() = fixture.trust.acceptedIssuers
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                fixture.trust.checkClientTrusted(chain, authType)
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                checked = chain.toList()
                fixture.trust.checkServerTrusted(chain, authType)
            }
        }
        CertificateProtocol.material(pem(fixture.chain), "phone-02.example.com", fixture.key,
            independentVersion(fixture.chain), recordingTrust)
        assertEquals(fixture.chain, checked)
    }

    @Test fun pemBundleRejectsNonCertificateBlock() {
        val fixture = fixture()
        val extra = StringWriter().also { out ->
            PemWriter(out).use { it.writeObject(PemObject("PUBLIC KEY", fixture.key.public.encoded)) }
        }.toString()
        problem("invalid_chain") {
            CertificateProtocol.material(pem(fixture.chain) + extra, "phone-02.example.com",
                fixture.key, independentVersion(fixture.chain), fixture.trust)
        }
    }

    private fun problem(code: String, action: () -> Unit) {
        try {
            action()
            fail("expected $code")
        } catch (error: CertificateProblem) {
            assertEquals(code, error.code)
        }
    }

    private fun candidate(address: String, priority: Int = 0) =
        Ipv6Candidate(InetAddress.getByName(address) as Inet6Address, 64, 0, 0, priority)

    @Test fun publicStateKeepsReadyWhileListenerIsUsableAndBackoffGrowsFast() {
        assertEquals("ready", CertificateStatusMapper.publicState(listenerActive = true, syncState = "waiting_network"))
        assertEquals("ready", CertificateStatusMapper.publicState(listenerActive = true, syncState = "error"))
        assertEquals("waiting_network", CertificateStatusMapper.publicState(listenerActive = false, syncState = "waiting_network"))
        assertEquals(5L, CertificateStatusMapper.transientRetryDelaySeconds(1))
        assertEquals(15L, CertificateStatusMapper.transientRetryDelaySeconds(2))
        assertEquals(30L, CertificateStatusMapper.transientRetryDelaySeconds(3))
        assertEquals(60L, CertificateStatusMapper.transientRetryDelaySeconds(4))
        assertEquals(60L, CertificateStatusMapper.transientRetryDelaySeconds(9))
    }

    @Test fun canonicalDerVersionHashMatchesCrossRepoGoldenVector() {
        val der = byteArrayOf(0x30, 0x03, 0x01, 0x02, 0x03)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(ByteBuffer.allocate(4).putInt(der.size).array())
        digest.update(der)
        val version = "sha256:" + digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(
            "sha256:d4fc3efc1a09cba694b25f01205c34e9d4c3565e7737056170c8fefb472f168f",
            version,
        )
    }

    private data class Fixture(val key: KeyPair, val chain: List<X509Certificate>, val trust: X509TrustManager)

    private fun fixture(expired: Boolean = false): Fixture {
        val rootKey = CertificateProtocol.generateKey()
        val key = CertificateProtocol.generateKey()
        val issuer = X500Name("CN=Test Certificate Authority")
        val now = System.currentTimeMillis()
        fun certificate(subject: X500Name, pair: KeyPair, ca: Boolean): X509Certificate {
            val builder = JcaX509v3CertificateBuilder(issuer, BigInteger.valueOf(if (ca) 1 else 2),
                Date(now - 86_400_000), Date(if (!ca && expired) now - 3_600_000 else now + 86_400_000),
                subject, pair.public)
            builder.addExtension(Extension.basicConstraints, true, BasicConstraints(ca))
            builder.addExtension(Extension.keyUsage, true, KeyUsage(if (ca) KeyUsage.keyCertSign else KeyUsage.digitalSignature))
            if (!ca) {
                builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
                builder.addExtension(Extension.subjectAlternativeName, false,
                    GeneralNames(GeneralName(GeneralName.dNSName, "phone-02.example.com")))
            }
            return JcaX509CertificateConverter().setProvider(CertificateProtocol.provider).getCertificate(
                builder.build(JcaContentSignerBuilder("SHA256withECDSA")
                    .setProvider(CertificateProtocol.provider).build(rootKey.private)))
        }
        val root = certificate(issuer, rootKey, true)
        val leaf = certificate(X500Name("CN=phone-02.example.com"), key, false)
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("root", root)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            .trustManagers.filterIsInstance<X509TrustManager>().single()
        return Fixture(key, listOf(leaf, root), trust)
    }

    private fun pem(chain: List<X509Certificate>): String = StringWriter().also { out ->
        PemWriter(out).use { writer -> chain.forEach { writer.writeObject(PemObject("CERTIFICATE", it.encoded)) } }
    }.toString()

    /** Hub's documented version definition, independently calculated from test certificates. */
    private fun independentVersion(chain: List<X509Certificate>): String {
        val bytes = chain.fold(byteArrayOf()) { acc, certificate ->
            val der = certificate.encoded
            acc + ByteBuffer.allocate(4).putInt(der.size).array() + der
        }
        return "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
