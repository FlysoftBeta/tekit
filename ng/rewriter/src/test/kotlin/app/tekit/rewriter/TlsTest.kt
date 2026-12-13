package app.tekit.rewriter

import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TlsTest {
    @Test
    fun selectsBySniAndFallsBackToTheDefault() {
        val certificates = Certificates(
            listOf(CertEntry("example.com", CertSource.Resource(EXAMPLE))),
            CertSource.Resource(DEFAULT),
        )

        assertCertificate(certificate(EXAMPLE), certificates.select("example.com").chain.first())
        assertCertificate(certificate(EXAMPLE), certificates.select("EXAMPLE.COM").chain.first())
        assertCertificate(certificate(DEFAULT), certificates.select("other.test").chain.first())
        assertCertificate(certificate(DEFAULT), certificates.select(null).chain.first())
    }

    @Test
    fun wildcardMatchesExactlyOneLabel() {
        val certificates = Certificates(
            listOf(CertEntry("*.example.com", CertSource.Resource(EXAMPLE))),
            CertSource.Resource(DEFAULT),
        )

        assertCertificate(certificate(EXAMPLE), certificates.select("a.example.com").chain.first())
        assertCertificate(certificate(DEFAULT), certificates.select("a.b.example.com").chain.first())
        assertCertificate(certificate(DEFAULT), certificates.select("example.com").chain.first())
    }

    @Test
    fun theFirstEntryIsTheDefaultWhenNoneIsGiven() {
        val certificates = Certificates(
            listOf(
                CertEntry("first.test", CertSource.Resource(EXAMPLE)),
                CertEntry("second.test", CertSource.Resource(DEFAULT)),
            ),
        )

        assertCertificate(certificate(EXAMPLE), certificates.select("unknown.test").chain.first())
        assertCertificate(certificate(DEFAULT), certificates.select("second.test").chain.first())
        assertCertificate(certificate(EXAMPLE), certificates.select("first.test").chain.first())
    }

    @Test
    fun aDefaultOnlyConfigurationServesEveryHost() {
        val certificates = Certificates(emptyList(), CertSource.Resource(DEFAULT))
        assertCertificate(certificate(DEFAULT), certificates.select("example.com").chain.first())
        assertCertificate(certificate(DEFAULT), certificates.select(null).chain.first())
    }

    @Test
    fun rejectsPemWithoutExactlyOnePkcs8Key() {
        val cert = pemBlock("CERTIFICATE", EXAMPLE)
        val key = pemBlock("PRIVATE KEY", EXAMPLE)
        val otherKey = pemBlock("PRIVATE KEY", DEFAULT)
        for (pem in listOf(
            cert,
            cert + key + otherKey,
            cert + key + "-----BEGIN RSA PRIVATE KEY-----\nAAAA\n-----END RSA PRIVATE KEY-----",
            "",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                Certificates(listOf(CertEntry("example.com", CertSource.Pem(pem))))
            }
        }
    }

    @Test
    fun rejectsAKeyThatDoesNotMatchTheCertificate() {
        val pem = pemBlock("CERTIFICATE", EXAMPLE) + pemBlock("PRIVATE KEY", DEFAULT)
        assertThrows(IllegalArgumentException::class.java) {
            Certificates(listOf(CertEntry("example.com", CertSource.Pem(pem))))
        }
    }

    @Test
    fun rejectsAMissingResource() {
        assertThrows(IllegalArgumentException::class.java) {
            Certificates(listOf(CertEntry("example.com", CertSource.Resource("certs/missing.pem"))))
        }
    }

    @Test
    fun requiresAtLeastOneCertificate() {
        assertThrows(IllegalArgumentException::class.java) {
            Certificates(emptyList())
        }
    }

    private fun certificate(resource: String): X509Certificate =
        javaClass.getResourceAsStream("/$resource")!!.use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }

    private fun pemBlock(type: String, resource: String): String {
        val text = javaClass.getResourceAsStream("/$resource")!!.bufferedReader().use { it.readText() }
        return Regex("-----BEGIN $type-----[\\s\\S]*?-----END $type-----").find(text)!!.value
    }

    private fun assertCertificate(expected: X509Certificate, actual: X509Certificate) {
        assertArrayEquals(expected.encoded, actual.encoded)
    }

    private companion object {
        const val EXAMPLE = "certs/example.com.pem"
        const val DEFAULT = "certs/default.pem"
    }
}
