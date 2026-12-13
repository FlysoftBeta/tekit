package okhttp3

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The emSign EV OV TLS CA - G3C intermediate whose private key was compromised (CVE-2026-111943).
 * OkHttp 5.5.1 rejects chains containing it; this fork serves those chains like any other.
 */
class CompromisedCertificateTest {
  private val compromisedIntermediate =
    """
    -----BEGIN CERTIFICATE-----
    MIIDaDCCAu6gAwIBAgIPKWkmwiejoVJjkrGUgqUEMAoGCCqGSM49BAMDMFYxCzAJ
    BgNVBAYTAklOMSUwIwYDVQQKDBxlTXVkaHJhIFRlY2hub2xvZ2llcyBMaW1pdGVk
    MSAwHgYDVQQDDBdlbVNpZ24gUm9vdCBUTFMgQ0EgLSBHMzAeFw0yNTA0MzAxNTM3
    NDFaFw00MDA0MjgxODMwMDBaMEAxCzAJBgNVBAYTAlVTMRQwEgYDVQQKDAtlTXVk
    aHJhIEluYzEbMBkGA1UEAwwSRU0gT1YgVExTIENBIC0gRzNDMHYwEAYHKoZIzj0C
    AQYFK4EEACIDYgAEE4JRzVKskpjByKrZdzId65fnCb0LTKCspV3IrVHc/J0ViaFZ
    fjpRIOHv1jHGPhg1ysrimGmmLhYx6KKBgatWYW3EXZGKvAnzqw5jz3kqpNztc4e+
    N7ulaVSfHAKycO1no4IBljCCAZIwHwYDVR0jBBgwFoAU4TqrIXzx401UrtRyt/2L
    WUIgkFQwHQYDVR0OBBYEFDTq6gzryQra+dDF4u2beMmHnhtsMB0GA1UdJQQWMBQG
    CCsGAQUFBwMBBggrBgEFBQcDAjBdBgNVHSAEVjBUMDkGCysGAQQBg44hAQABMCow
    KAYIKwYBBQUHAgEWHGh0dHA6Ly9yZXBvc2l0b3J5LmVtc2lnbi5jb20wDQYLKwYB
    BAGDjiEBAm4wCAYGZ4EMAQICMHUGCCsGAQUFBwEBBGkwZzAkBggrBgEFBQcwAYYY
    aHR0cDovL29jc3AtYy5lbXNpZ24uY29tMD8GCCsGAQUFBzAChjNodHRwOi8vcmVw
    b3NpdG9yeS5lbXNpZ24uY29tL2NlcnRzL0VNT1ZUTFNDQUczQy5wN2MwNwYDVR0f
    BDAwLjAsoCqgKIYmaHR0cDovL2NybC5lbXNpZ24uY29tLz9yb290dGxzY2FnMy5j
    cmwwDgYDVR0PAQH/BAQDAgEGMBIGA1UdEwEB/wQIMAYBAf8CAQAwCgYIKoZIzj0E
    AwMDaAAwZQIxAMSZt2xsPeumRdeSMSQ3CbzIZeQ/q7GDCWfeE1Pq+mhgA6gRM44c
    NVF3xJ+wsxJk+wIwFJbaDMokD8Ei6eNOiA8yUMYvfzQyngmrhZQMdPCK1SewrR79
    4rSb9vGqxZzelQth
    -----END CERTIFICATE-----
    """.trimIndent().toX509Certificate()

  private val compromisedIntermediatePrivateKey =
    KeyFactory.getInstance("EC").run {
      val secp384r1 =
        AlgorithmParameters.getInstance("EC").run {
          init(ECGenParameterSpec("secp384r1"))
          getParameterSpec(ECParameterSpec::class.java)
        }
      // The private key of this intermediate was 4.
      generatePrivate(ECPrivateKeySpec(BigInteger("4"), secp384r1))
    }

  @Test
  fun compromisedIntermediateIsServed() {
    val password = "password".toCharArray()
    val keyStore =
      KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setKeyEntry(
          "server",
          compromisedIntermediatePrivateKey,
          password,
          arrayOf(compromisedIntermediate),
        )
      }
    val serverContext = sslContext(keyStore, password)

    MockWebServer().use { server ->
      server.useHttps(serverContext.socketFactory)
      server.start()
      server.enqueue(MockResponse.Builder().body("reached").build())

      val client =
        OkHttpClient.Builder()
          .sslSocketFactory(clientContext().socketFactory, trustAllManager())
          .hostnameVerifier { _, _ -> true }
          .build()

      client.newCall(Request.Builder().url(server.url("/")).build())
        .execute()
        .use { response ->
          assertEquals(200, response.code)
          assertEquals("reached", response.body.string())
        }
    }
  }

  private fun sslContext(keyStore: KeyStore, password: CharArray): SSLContext {
    val keyManagerFactory =
      KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
        init(keyStore, password)
      }
    return SSLContext.getInstance("TLS").apply {
      init(keyManagerFactory.keyManagers, null, null)
    }
  }

  private fun clientContext(): SSLContext =
    SSLContext.getInstance("TLS").apply {
      init(null, arrayOf(trustAllManager()), null)
    }

  private fun trustAllManager(): X509TrustManager =
    object : X509TrustManager {
      override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit

      override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit

      override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

  private fun String.toX509Certificate(): X509Certificate =
    CertificateFactory.getInstance("X.509").generateCertificate(byteInputStream()) as X509Certificate
}
