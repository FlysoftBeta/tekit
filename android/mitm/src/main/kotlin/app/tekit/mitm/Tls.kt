package app.tekit.mitm

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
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
import java.util.regex.Pattern
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509ExtendedKeyManager

internal fun tlsSocketFactory(certs: List<CertEntry>, defaultCert: CertSource): SSLSocketFactory {
    val keyManager = SniKeyManager(certs, defaultCert)
    try {
        return SSLContext.getInstance("TLS").apply {
            init(arrayOf(keyManager), null, null)
        }.socketFactory
    } catch (error: GeneralSecurityException) {
        throw RpcException(ErrorCode.INTERNAL, "Could not initialize MITM TLS", error)
    }
}

internal fun SSLSocketFactory.layer(socket: Socket, prefix: ByteArray): SSLSocket {
    // JSSE replays bytes that were already consumed from the socket; Conscrypt only layers sockets.
    val layered = if (System.getProperty("java.vm.name") == "Dalvik") {
        createSocket(PrefixedSocket(socket, prefix), socket.inetAddress.hostAddress, socket.port, true)
    } else {
        createSocket(socket, ByteArrayInputStream(prefix), true)
    }
    return layered as SSLSocket
}

private class PrefixedSocket(private val socket: Socket, prefix: ByteArray) : Socket(null as SocketImpl?) {
    private val input = SequenceInputStream(ByteArrayInputStream(prefix), socket.getInputStream())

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

/** The captured ClientHello wire bytes and the server name announced in its SNI extension. */
internal class ClientHello(val records: ByteArray, val sni: String?)

/**
 * Reads the TLS handshake records of a ClientHello after the caller consumed its first byte (the
 * handshake record type, 0x16). The consumed bytes are captured so the handshake can be replayed to
 * a server-mode [SSLSocket], and the SNI is parsed before the handshake so transparent
 * interception can choose the certificate without a CONNECT target.
 */
internal fun readClientHello(input: InputStream, firstByte: Int): ClientHello {
    if (firstByte != HANDSHAKE_RECORD) badRequest("Expected a TLS handshake record")
    val records = ByteArrayOutputStream()
    records.write(firstByte)
    val handshake = ByteArrayOutputStream()
    var firstRecord = true
    var handshakeLength = -1
    while (true) {
        val length = if (firstRecord) {
            val rest = readFully(input, 4)
            records.write(rest)
            firstRecord = false
            readUInt16(rest, 2)
        } else {
            val header = readFully(input, 5)
            if (header[0].toInt() and 0xff != HANDSHAKE_RECORD) badRequest("Expected a TLS handshake record")
            records.write(header)
            readUInt16(header, 3)
        }
        if (length == 0 || length > MAX_TLS_RECORD_SIZE || records.size() + length > MAX_CLIENT_HELLO_SIZE) {
            badRequest("TLS ClientHello is too large")
        }
        val payload = readFully(input, length)
        records.write(payload)
        handshake.write(payload)
        if (handshakeLength < 0 && handshake.size() >= HANDSHAKE_HEADER_SIZE) {
            val message = handshake.toByteArray()
            if (message[0].toInt() != CLIENT_HELLO_TYPE) badRequest("Expected a TLS ClientHello")
            handshakeLength = ((message[1].toInt() and 0xff) shl 16) or
                ((message[2].toInt() and 0xff) shl 8) or
                (message[3].toInt() and 0xff)
            if (handshakeLength < MIN_CLIENT_HELLO_SIZE || handshakeLength > MAX_CLIENT_HELLO_SIZE) {
                badRequest("Invalid TLS ClientHello")
            }
        }
        if (handshakeLength >= 0 && handshake.size() >= HANDSHAKE_HEADER_SIZE + handshakeLength) {
            val body = handshake.toByteArray().copyOfRange(HANDSHAKE_HEADER_SIZE, HANDSHAKE_HEADER_SIZE + handshakeLength)
            return ClientHello(records.toByteArray(), parseSni(body))
        }
    }
}

private fun readFully(input: InputStream, count: Int): ByteArray {
    val bytes = ByteArray(count)
    var offset = 0
    while (offset < count) {
        val read = input.read(bytes, offset, count - offset)
        if (read < 0) throw IOException("Unexpected EOF in TLS ClientHello")
        offset += read
    }
    return bytes
}

private fun parseSni(body: ByteArray): String? {
    var offset = 2 + 32 // legacy_version and random
    offset = skip(body, offset, 1) // legacy_session_id
    offset = skip(body, offset, 2) // cipher_suites
    offset = skip(body, offset, 1) // legacy_compression_methods
    if (offset == body.size) return null
    val extensionsLength = readUInt16(body, offset)
    offset += 2
    if (extensionsLength != body.size - offset) badRequest("Invalid TLS ClientHello extensions")
    val end = offset + extensionsLength
    while (offset + 4 <= end) {
        val type = readUInt16(body, offset)
        val length = readUInt16(body, offset + 2)
        offset += 4
        if (offset + length > end) badRequest("Invalid TLS extension")
        if (type == SERVER_NAME_EXTENSION) return parseServerName(body, offset, length)
        offset += length
    }
    if (offset != end) badRequest("Invalid TLS ClientHello extensions")
    return null
}

private fun parseServerName(body: ByteArray, offset: Int, length: Int): String? {
    if (length < 2) badRequest("Invalid TLS server name extension")
    var index = offset
    val listLength = readUInt16(body, index)
    index += 2
    if (listLength != length - 2) badRequest("Invalid TLS server name list")
    val end = index + listLength
    while (index + 3 <= end) {
        val nameType = body[index].toInt() and 0xff
        val nameLength = readUInt16(body, index + 1)
        index += 3
        if (nameLength == 0 || index + nameLength > end) badRequest("Invalid TLS server name")
        if (nameType == HOST_NAME_TYPE) {
            val host = String(body, index, nameLength, Charsets.US_ASCII)
            if (host.any { it.code <= 32 || it.code >= 127 }) badRequest("Invalid TLS server name")
            return host
        }
        index += nameLength
    }
    if (index != end) badRequest("Invalid TLS server name list")
    return null
}

private fun skip(body: ByteArray, offset: Int, lengthBytes: Int): Int {
    if (offset + lengthBytes > body.size) badRequest("Invalid TLS ClientHello")
    val length = if (lengthBytes == 1) body[offset].toInt() and 0xff else readUInt16(body, offset)
    val next = offset + lengthBytes + length
    if (next > body.size) badRequest("Invalid TLS ClientHello")
    return next
}

private fun readUInt16(bytes: ByteArray, offset: Int): Int {
    if (offset + 2 > bytes.size) badRequest("Invalid TLS ClientHello")
    return ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)
}

private const val HANDSHAKE_RECORD = 0x16
private const val CLIENT_HELLO_TYPE = 0x01
private const val HANDSHAKE_HEADER_SIZE = 4
private const val MIN_CLIENT_HELLO_SIZE = 38
private const val MAX_CLIENT_HELLO_SIZE = 64 * 1024
private const val MAX_TLS_RECORD_SIZE = 16 * 1024
private const val SERVER_NAME_EXTENSION = 0
private const val HOST_NAME_TYPE = 0

private class SniKeyManager(certs: List<CertEntry>, defaultCert: CertSource) : X509ExtendedKeyManager() {
    private val patterns: List<Pair<Pattern, String>>
    private val defaultAlias: String
    private val certificatesByAlias: Map<String, Certificate>

    init {
        val certificates = mutableMapOf<CertSource, Certificate>()
        val aliases = mutableMapOf<CertSource, String>()

        fun alias(source: CertSource, description: String): String = aliases.getOrPut(source) {
            val alias = "cert-${aliases.size}"
            certificates[source] = loadCertificate(source, description)
            alias
        }

        patterns = certs.map { entry ->
            glob(entry.hostPattern, ignoreCase = true) to alias(entry.source, "certificate for ${entry.hostPattern}")
        }
        defaultAlias = alias(defaultCert, "default certificate")
        certificatesByAlias = aliases.entries.associate { (source, alias) -> alias to certificates.getValue(source) }
    }

    private fun chooseAlias(keyType: String, host: String?): String? {
        val folded = host?.let(::foldHost)
        val alias = folded?.let { name -> patterns.firstOrNull { it.first.matcher(name).matches() }?.second }
            ?: defaultAlias
        return alias.takeIf { certificatesByAlias.getValue(it).key.algorithm == keyType }
    }

    override fun chooseServerAlias(keyType: String, issuers: Array<out Principal>?, socket: Socket?): String? =
        chooseAlias(keyType, (socket as? SSLSocket)?.handshakeSession.sniHost())

    override fun chooseEngineServerAlias(keyType: String, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
        chooseAlias(keyType, engine?.handshakeSession.sniHost())

    override fun getServerAliases(keyType: String, issuers: Array<out Principal>?): Array<String> =
        certificatesByAlias.filterValues { it.key.algorithm == keyType }.keys.toTypedArray()

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? = certificatesByAlias[alias]?.chain?.copyOf()
    override fun getPrivateKey(alias: String?): PrivateKey? = certificatesByAlias[alias]?.key
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? =
        null
}

private class Certificate(val chain: Array<X509Certificate>, val key: PrivateKey)

private val pemBlock = Regex("""-----BEGIN (CERTIFICATE|PRIVATE KEY)-----\s+([A-Za-z0-9+/=\s]+)-----END \1-----""")
private val whitespace = Regex("""\s+""")
private val ecKeyOid = byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x02, 0x01)
private val rsaKeyOid = byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01)

private fun loadCertificate(source: CertSource, description: String): Certificate {
    try {
        val pem = when (source) {
            is CertSource.Resource -> SniKeyManager::class.java.getResourceAsStream("/${source.path}")
                ?.bufferedReader()?.use { it.readText() } ?: throw IOException("Resource not found")
            is CertSource.Pem -> source.pem
        }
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
        throw RpcException(ErrorCode.IO_ERROR, "Could not read MITM $description", error)
    } catch (error: GeneralSecurityException) {
        throw RpcException(ErrorCode.BAD_REQUEST, "Invalid MITM $description", error)
    } catch (error: IllegalArgumentException) {
        throw RpcException(ErrorCode.BAD_REQUEST, "Invalid MITM $description", error)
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
