package app.tekit.rewriter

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

/** Where one certificate chain and its PKCS#8 key come from. Both travel in one PEM string. */
sealed interface CertSource {
    /** PEM supplied at runtime, e.g. read by the App from its private files. */
    data class Pem(val pem: String) : CertSource

    /** PEM packaged as a classpath resource, e.g. `certs/default.pem`. */
    data class Resource(val path: String) : CertSource
}

/** A certificate served for the hosts matching [hostPattern]. */
data class CertEntry(val hostPattern: String, val source: CertSource)

/**
 * The server certificates, parsed eagerly. A host picks the first entry whose glob matches its SNI
 * (case-insensitive); without a match, or without SNI, the default is used. An explicit
 * [defaultSource] wins; otherwise the first entry is the default.
 */
class Certificates(
    entries: List<CertEntry>,
    defaultSource: CertSource? = null,
) {
    private val patterns: List<Pair<Pattern, CertSource>>
    private val defaultSource: CertSource
    private val loaded: Map<CertSource, LoadedCertificate>
    private val keyManager: X509ExtendedKeyManager

    init {
        require(entries.isNotEmpty() || defaultSource != null) {
            "Certificates requires at least one certificate"
        }
        val sources = LinkedHashMap<CertSource, LoadedCertificate>()
        patterns = entries.map { entry ->
            glob(entry.hostPattern, ignoreCase = true, host = true) to entry.source
        }
        this.defaultSource = defaultSource ?: entries.first().source
        for (entry in entries) {
            load(entry.source, "certificate for ${entry.hostPattern}", sources)
        }
        load(this.defaultSource, "default certificate", sources)
        loaded = sources
        keyManager = SniKeyManager(patterns, this.defaultSource, sources)
    }

    /** The certificate selected for [host]; internal so tests can assert the choice without TLS. */
    internal fun select(host: String?): LoadedCertificate {
        val source = host
            ?.let { name -> patterns.firstOrNull { it.first.matcher(name).matches() }?.second }
            ?: defaultSource
        return loaded.getValue(source)
    }

    internal fun socketFactory(): SSLSocketFactory = try {
        SSLContext.getInstance("TLS").apply {
            init(arrayOf(keyManager), null, null)
        }.socketFactory
    } catch (error: GeneralSecurityException) {
        throw IllegalArgumentException("Could not initialize TLS", error)
    }

    private fun load(source: CertSource, description: String, into: MutableMap<CertSource, LoadedCertificate>) {
        if (source in into) return
        into[source] = parseCertificate(source, description, "cert-${into.size}")
    }
}

/** One parsed chain and key. [alias] is the JSSE key-manager identifier. */
internal class LoadedCertificate(
    val alias: String,
    val chain: Array<X509Certificate>,
    val key: PrivateKey,
)

private class SniKeyManager(
    private val patterns: List<Pair<Pattern, CertSource>>,
    private val defaultSource: CertSource,
    private val certificates: Map<CertSource, LoadedCertificate>,
) : X509ExtendedKeyManager() {
    private val byAlias = certificates.values.associateBy { it.alias }

    private fun aliasFor(keyType: String, host: String?): String? {
        val source = host
            ?.let { name -> patterns.firstOrNull { it.first.matcher(name).matches() }?.second }
            ?: defaultSource
        val certificate = certificates.getValue(source)
        return certificate.alias.takeIf { certificate.key.algorithm == keyType }
    }

    override fun chooseServerAlias(keyType: String, issuers: Array<out Principal>?, socket: Socket?): String? =
        aliasFor(keyType, (socket as? SSLSocket)?.handshakeSession.sniHost())

    override fun chooseEngineServerAlias(keyType: String, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
        aliasFor(keyType, engine?.handshakeSession.sniHost())

    override fun getServerAliases(keyType: String, issuers: Array<out Principal>?): Array<String> =
        byAlias.values.filter { it.key.algorithm == keyType }.map { it.alias }.toTypedArray()

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
        alias?.let { byAlias[it]?.chain?.copyOf() }

    override fun getPrivateKey(alias: String?): PrivateKey? = alias?.let { byAlias[it]?.key }

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

    override fun chooseClientAlias(
        keyType: Array<out String>?,
        issuers: Array<out Principal>?,
        socket: Socket?,
    ): String? = null
}

internal fun SSLSession?.sniHost(): String? =
    (this as? ExtendedSSLSession)?.requestedServerNames?.firstNotNullOfOrNull { (it as? SNIHostName)?.asciiName }

/**
 * Layers TLS over [socket], replaying [prefix] that the transparent-mode ClientHello reader
 * consumed. SunJSSE accepts consumed bytes directly; Android's Conscrypt only layers sockets, so
 * there the consumed bytes are replayed through a wrapper socket.
 */
internal fun SSLSocketFactory.layer(socket: Socket, prefix: ByteArray): SSLSocket {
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

/**
 * Makes [this] a server-mode socket and advertises HTTP/1.1. Android 9's [javax.net.ssl.SSLParameters]
 * has no ALPN setter, so the setter throws [NoSuchMethodError]; the server then advertises no
 * protocol and the client falls back to HTTP/1.1, which is all this server speaks.
 */
internal fun SSLSocket.startServerHandshake() {
    useClientMode = false
    try {
        sslParameters = sslParameters.apply {
            applicationProtocols = arrayOf("http/1.1")
        }
    } catch (_: NoSuchMethodError) {
        // See the KDoc.
    }
    startHandshake()
}

/** The captured ClientHello wire bytes and the server name announced in its SNI extension. */
internal class ClientHello(val records: ByteArray, val sni: String?)

/**
 * Reads the TLS handshake records of a ClientHello after the caller consumed its first byte (the
 * handshake record type, 0x16). The records are captured so the handshake can be replayed to a
 * server-mode [SSLSocket], and the SNI is parsed before the handshake so transparent interception
 * can choose the destination without a CONNECT target.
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
            val body = handshake.toByteArray()
                .copyOfRange(HANDSHAKE_HEADER_SIZE, HANDSHAKE_HEADER_SIZE + handshakeLength)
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

private val pemBlock = Regex("""-----BEGIN (CERTIFICATE|PRIVATE KEY)-----\s+([A-Za-z0-9+/=\s]+)-----END \1-----""")
private val whitespace = Regex("""\s+""")
private val ecKeyOid = byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x02, 0x01)
private val rsaKeyOid =
    byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01)

/**
 * Parses one PEM: one or more CERTIFICATE blocks plus exactly one PKCS#8 PRIVATE KEY block. Any
 * other block, a missing key or a key that does not match the first certificate is rejected.
 */
private fun parseCertificate(source: CertSource, description: String, alias: String): LoadedCertificate {
    val pem = try {
        when (source) {
            is CertSource.Pem -> source.pem
            is CertSource.Resource -> readResource(source.path)
        }
    } catch (error: IOException) {
        throw IllegalArgumentException("Could not read $description", error)
    }
    try {
        require(pemBlock.replace(pem, "").isBlank()) {
            "Invalid PEM for $description: only CERTIFICATE and PRIVATE KEY blocks are allowed"
        }
        val blocks = pemBlock.findAll(pem).map { block ->
            val (type, base64) = block.destructured
            type to Base64.getDecoder().decode(whitespace.replace(base64, ""))
        }.toList()

        val certificateFactory = CertificateFactory.getInstance("X.509")
        val chain = blocks.filter { it.first == "CERTIFICATE" }.map { (_, der) ->
            val input = ByteArrayInputStream(der)
            val certificate = certificateFactory.generateCertificate(input) as X509Certificate
            require(input.available() == 0) { "Invalid PEM for $description: trailing certificate data" }
            certificate
        }.toTypedArray()
        require(chain.isNotEmpty()) { "Invalid PEM for $description: missing certificate chain" }

        val keys = blocks.filter { it.first == "PRIVATE KEY" }
        require(keys.size == 1) { "Invalid PEM for $description: expected exactly one PKCS#8 private key" }
        val encodedKey = keys.single().second
        val algorithm = privateKeyAlgorithm(encodedKey, description)
        val key = KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(encodedKey))
        val signature = Signature.getInstance(if (algorithm == "EC") "SHA256withECDSA" else "SHA256withRSA")
        signature.initSign(key)
        signature.update(encodedKey[0])
        val proof = signature.sign()
        signature.initVerify(chain.first().publicKey)
        signature.update(encodedKey[0])
        require(signature.verify(proof)) {
            "Invalid PEM for $description: the private key does not match the certificate"
        }
        return LoadedCertificate(alias, chain, key)
    } catch (error: GeneralSecurityException) {
        throw IllegalArgumentException("Invalid $description", error)
    }
}

private fun readResource(path: String): String {
    val name = "/" + path.removePrefix("/")
    val stream = Certificates::class.java.getResourceAsStream(name)
        ?: throw IOException("Certificate resource not found: $name")
    return stream.bufferedReader().use { it.readText() }
}

private fun privateKeyAlgorithm(encoded: ByteArray, description: String): String {
    val encodedKey = ByteBuffer.wrap(encoded)
    val key = encodedKey.derValue(0x30, description)
    require(!encodedKey.hasRemaining()) { "Invalid PKCS#8 data for $description" }
    key.derValue(0x02, description) // PKCS#8 version
    val algorithm = key.derValue(0x30, description)
    val oid = algorithm.derValue(0x06, description)
    return when {
        oid == ByteBuffer.wrap(ecKeyOid) -> "EC"
        oid == ByteBuffer.wrap(rsaKeyOid) -> "RSA"
        else -> throw IllegalArgumentException("Unsupported PKCS#8 key algorithm for $description")
    }
}

private fun ByteBuffer.derValue(tag: Int, description: String): ByteBuffer {
    require(remaining() >= 2 && get().toInt() and 0xff == tag) { "Invalid PKCS#8 tag for $description" }
    val lengthByte = get().toInt() and 0xff
    var length = lengthByte.toLong()
    if (lengthByte >= 128) {
        val bytes = lengthByte and 0x7f
        require(bytes in 1..4 && remaining() >= bytes) { "Invalid PKCS#8 length for $description" }
        length = 0
        repeat(bytes) { length = (length shl 8) + (get().toInt() and 0xff) }
        require(length >= 128 && length shr (8 * (bytes - 1)) != 0L) {
            "Non-minimal PKCS#8 length for $description"
        }
    }
    require(length <= remaining()) { "Truncated PKCS#8 value for $description" }
    val value = slice()
    value.limit(length.toInt())
    position(position() + length.toInt())
    return value
}
