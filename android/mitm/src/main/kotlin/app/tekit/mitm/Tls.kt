package app.tekit.mitm

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.PushbackInputStream
import java.net.Socket
import java.net.SocketImpl
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Principal
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509ExtendedKeyManager

internal fun tlsSocketFactory(certs: List<CertEntry>, defaultCert: String): SSLSocketFactory {
    val keyManager = SniKeyManager(certs, defaultCert)
    try {
        return SSLContext.getInstance("TLS").apply {
            init(arrayOf(keyManager), null, null)
        }.socketFactory
    } catch (error: GeneralSecurityException) {
        throw RpcException(ErrorCode.INTERNAL, "Could not initialize MITM TLS", error)
    }
}

internal fun SSLSocketFactory.layer(socket: Socket, firstByte: Int): SSLSocket {
    // Android Conscrypt only supports layering over a socket, so replay the byte in its input.
    val layered = if (System.getProperty("java.vm.name") == "Dalvik") {
        createSocket(PrefixedSocket(socket, firstByte), socket.inetAddress.hostAddress, socket.port, true)
    } else {
        createSocket(socket, ByteArrayInputStream(byteArrayOf(firstByte.toByte())), true)
    }
    return layered as SSLSocket
}

private class PrefixedSocket(private val socket: Socket, firstByte: Int) : Socket(null as SocketImpl?) {
    private val input = PushbackInputStream(socket.getInputStream()).apply { unread(firstByte) }

    override fun getInputStream() = input
    override fun getOutputStream() = socket.getOutputStream()
    override fun getInetAddress() = socket.inetAddress
    override fun getPort() = socket.port
    override fun isConnected() = socket.isConnected
    override fun isClosed() = socket.isClosed
    override fun getSoTimeout() = socket.soTimeout
    override fun setSoTimeout(timeout: Int) {
        socket.soTimeout = timeout
    }
    override fun close() = socket.close()
}

internal fun SSLSession?.sniHost(): String? =
    (this as? ExtendedSSLSession)?.requestedServerNames?.firstNotNullOfOrNull { (it as? SNIHostName)?.asciiName }

private class SniKeyManager(certs: List<CertEntry>, private val defaultCert: String) : X509ExtendedKeyManager() {
    private val patterns = certs.map { glob(it.hostPattern, ignoreCase = true) to it.pemResource }
    private val certsByAlias = (certs.map { it.pemResource } + defaultCert).distinct().associateWith(::loadCertificate)

    private fun chooseAlias(keyType: String, host: String?): String? {
        val folded = host?.let(::foldHost)
        val alias = folded?.let { name -> patterns.firstOrNull { it.first.matcher(name).matches() }?.second }
            ?: defaultCert
        return alias.takeIf { certsByAlias.getValue(it).key.algorithm == keyType }
    }

    override fun chooseServerAlias(keyType: String, issuers: Array<out Principal>?, socket: Socket?): String? =
        chooseAlias(keyType, (socket as? SSLSocket)?.handshakeSession.sniHost())

    override fun chooseEngineServerAlias(keyType: String, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
        chooseAlias(keyType, engine?.handshakeSession.sniHost())

    override fun getServerAliases(keyType: String, issuers: Array<out Principal>?): Array<String> =
        certsByAlias.filterValues { it.key.algorithm == keyType }.keys.toTypedArray()

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? = certsByAlias[alias]?.chain?.copyOf()
    override fun getPrivateKey(alias: String?): PrivateKey? = certsByAlias[alias]?.key
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? =
        null
}

private class Certificate(val chain: Array<X509Certificate>, val key: PrivateKey)

private val pemBlock = Regex("""-----BEGIN (CERTIFICATE|PRIVATE KEY)-----\s+([A-Za-z0-9+/=\s]+)-----END \1-----""")
private val whitespace = Regex("""\s+""")
private val ecKeyOid = byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x02, 0x01)
private val rsaKeyOid = byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01)

private fun loadCertificate(resource: String): Certificate {
    try {
        val pem = SniKeyManager::class.java.getResourceAsStream("/$resource")
            ?.bufferedReader()?.use { it.readText() } ?: throw IOException("Resource not found")
        require(pemBlock.replace(pem, "").isBlank()) { "Invalid PEM" }
        val blocks = pemBlock.findAll(pem).map { block ->
            val (type, base64) = block.destructured
            type to Base64.getDecoder().decode(whitespace.replace(base64, ""))
        }.toList()

        val certificates = CertificateFactory.getInstance("X.509")
        val chain = blocks.filter { it.first == "CERTIFICATE" }.map { (_, der) ->
            val input = ByteArrayInputStream(der)
            val certificate = certificates.generateCertificate(input) as X509Certificate
            require(input.available() == 0) { "Trailing certificate data" }
            certificate
        }.toTypedArray()
        require(chain.isNotEmpty()) { "Missing certificate chain" }

        val encodedKey = blocks.singleOrNull { it.first == "PRIVATE KEY" }?.second
            ?: throw IllegalArgumentException("Expected one PKCS#8 private key")
        val algorithm = privateKeyAlgorithm(encodedKey)
        val key = KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(encodedKey))
        val signature = Signature.getInstance(if (algorithm == "EC") "SHA256withECDSA" else "SHA256withRSA")
        signature.initSign(key)
        signature.update(encodedKey[0])
        val proof = signature.sign()
        signature.initVerify(chain.first().publicKey)
        signature.update(encodedKey[0])
        require(signature.verify(proof)) { "Private key does not match the certificate" }
        return Certificate(chain, key)
    } catch (error: IOException) {
        throw RpcException(ErrorCode.IO_ERROR, "Could not read MITM certificate $resource", error)
    } catch (error: GeneralSecurityException) {
        throw RpcException(ErrorCode.BAD_REQUEST, "Invalid MITM certificate $resource", error)
    } catch (error: IllegalArgumentException) {
        throw RpcException(ErrorCode.BAD_REQUEST, "Invalid MITM certificate $resource", error)
    }
}

private fun privateKeyAlgorithm(encoded: ByteArray): String {
    val encodedKey = ByteBuffer.wrap(encoded)
    val key = encodedKey.derValue(0x30)
    require(!encodedKey.hasRemaining()) { "Trailing PKCS#8 data" }
    key.derValue(0x02) // PKCS#8 version
    val algorithm = key.derValue(0x30)
    val oid = algorithm.derValue(0x06)
    return when {
        oid == ByteBuffer.wrap(ecKeyOid) -> "EC"
        oid == ByteBuffer.wrap(rsaKeyOid) -> "RSA"
        else -> throw IllegalArgumentException("Unsupported PKCS#8 key algorithm")
    }
}

private fun ByteBuffer.derValue(tag: Int): ByteBuffer {
    require(remaining() >= 2 && get().toInt() and 0xff == tag) { "Invalid PKCS#8 tag" }
    val lengthByte = get().toInt() and 0xff
    var length = lengthByte.toLong()
    if (lengthByte >= 128) {
        val bytes = lengthByte and 0x7f
        require(bytes in 1..4 && remaining() >= bytes) { "Invalid PKCS#8 length" }
        length = 0
        repeat(bytes) { length = (length shl 8) + (get().toInt() and 0xff) }
        require(length >= 128 && length shr (8 * (bytes - 1)) != 0L) { "Non-minimal PKCS#8 length" }
    }
    require(length <= remaining()) { "Truncated PKCS#8 value" }
    val value = slice()
    value.limit(length.toInt())
    position(position() + length.toInt())
    return value
}
