package app.tekit.daemon.companion

import android.os.SystemClock
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.PrimaryBinding
import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.ByteArrayOutputStream

/**
 * The `Settings.Global` key for the forced-offline window's operation journal. The main-user
 * settings scope stores it for recovery.
 */
internal const val COMPANION_SETUP_JOURNAL_KEY = "tekit_companion_setup_journal"
internal const val PRIVATE_DNS_MODE = "private_dns_mode"
internal const val PRIVATE_DNS_SPECIFIER = "private_dns_specifier"

/** Restores the state recorded by an interrupted setup without starting a new setup. */
internal fun recoverCompanionSetupJournal(steps: CompanionSetupRecoverySteps) {
    val stored = steps.readPreviousJournal() ?: return
    val previous = try {
        CompanionSetupJournalCodec.decode(stored)
    } catch (failure: IllegalArgumentException) {
        throw RpcException(ErrorCode.INTERNAL, "the setup journal is not valid: ${failure.describe()}", failure)
    }
    steps.checkRecoverySafety(previous)
    recoveryStep("restore the main Private DNS of the previous setup") {
        steps.restorePrivateDns(previous.privateDns)
    }
    recoveryStep("restore mdmservice for the previous setup") {
        steps.restoreMdmservice(previous.mdmserviceUid)
    }
    recoveryStep("clear the previous setup journal", steps::clearJournal)
}

private inline fun recoveryStep(action: String, restore: () -> Unit) {
    try {
        restore()
    } catch (failure: Exception) {
        val error = companionSetupError(action, failure)
        throw RpcException(error.code, error.message, failure)
    }
}

internal fun recoverInterruptedCompanionSetup(runtime: DaemonRuntime, binding: PrimaryBinding) =
    recoverCompanionSetupJournal(MainCompanionSetupRecovery(runtime, binding))

internal class MainCompanionSetupRecovery(
    private val runtime: DaemonRuntime,
    binding: PrimaryBinding,
) : CompanionSetupRecoverySteps {
    private val settings = runtime.mainScope.settings
    private val packages = binding.mainPackages

    override fun readPreviousJournal(): String? = settings.global(COMPANION_SETUP_JOURNAL_KEY)

    override fun clearJournal() {
        putAndVerify(COMPANION_SETUP_JOURNAL_KEY, null)
    }

    fun writeJournal(state: CompanionSetupState) {
        if (readPreviousJournal() != null) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "a previous setup journal is still recorded; recover it before a new setup",
            )
        }
        putAndVerify(COMPANION_SETUP_JOURNAL_KEY, CompanionSetupJournalCodec.encode(state))
    }

    override fun checkRecoverySafety(state: CompanionSetupState) {
        restartableMdmserviceUid(state.mdmserviceUid)
    }

    override fun restorePrivateDns(state: PrivateDnsState) {
        putAndVerify(PRIVATE_DNS_MODE, state.mode)
        putAndVerify(PRIVATE_DNS_SPECIFIER, state.specifier)
    }

    override fun restoreMdmservice(uid: Int?) {
        val currentUid = restartableMdmserviceUid(uid) ?: return
        runtime.providers.killUid(currentUid, "tekit: restore Companion setup")
        awaitMdmservice(currentUid)
    }

    fun restartableMdmserviceUid(uid: Int?): Int? {
        if (uid == null) return null
        val currentUid = mdmserviceUid() ?: return null
        if (currentUid != uid) {
            throw RpcException(ErrorCode.UNAVAILABLE, "the main mdmservice UID has changed")
        }
        if (settings.secure(EnsureTargets.ALWAYS_ON_VPN_APP) == Endpoints.MDM_SERVICE_PACKAGE) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the main profile's always-on VPN is provided by mdmservice",
            )
        }
        return currentUid
    }

    fun mdmserviceUid(): Int? = try {
        packages.getPackageUid(Endpoints.MDM_SERVICE_PACKAGE)
    } catch (failure: RpcException) {
        if (failure.code == ErrorCode.NOT_FOUND) null else throw failure
    }

    fun awaitMdmservice(uid: Int) {
        val deadline = SystemClock.uptimeMillis() + MDM_RESTART_TIMEOUT_MS
        while (runtime.providers.isUidRunning(uid)) {
            if (SystemClock.uptimeMillis() >= deadline) {
                throw RpcException(
                    ErrorCode.TIMEOUT,
                    "mdmservice uid $uid did not stop within ${MDM_RESTART_TIMEOUT_MS}ms",
                )
            }
            SystemClock.sleep(MDM_RESTART_POLL_MS)
        }
        while (true) {
            try {
                runtime.mdmCatalog.queryByPackage(Endpoints.APP_PACKAGE)
                return
            } catch (failure: Exception) {
                if (SystemClock.uptimeMillis() >= deadline) {
                    throw RpcException(
                        ErrorCode.TIMEOUT,
                        "mdmservice uid $uid did not restart within ${MDM_RESTART_TIMEOUT_MS}ms: ${failure.describe()}",
                        failure,
                    )
                }
                SystemClock.sleep(MDM_RESTART_POLL_MS)
            }
        }
    }

    private fun putAndVerify(key: String, value: String?) {
        val deadline = SystemClock.uptimeMillis() + SETTINGS_READ_BACK_TIMEOUT_MS
        while (settings.global(key) != value) {
            settings.putGlobal(key, value)
            if (settings.global(key) == value) return
            if (SystemClock.uptimeMillis() >= deadline) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "could not verify the $key write within ${SETTINGS_READ_BACK_TIMEOUT_MS}ms",
                )
            }
            SystemClock.sleep(SETTINGS_READ_BACK_POLL_MS)
        }
    }

    private companion object {
        const val MDM_RESTART_TIMEOUT_MS = 20_000L
        const val MDM_RESTART_POLL_MS = 200L
        const val SETTINGS_READ_BACK_TIMEOUT_MS = 2_000L
        const val SETTINGS_READ_BACK_POLL_MS = 200L
    }
}

/**
 * Encodes and decodes the captured [CompanionSetupState] stored in the setup operation journal.
 *
 * The format is a fixed header (`format/version`) followed by one `key=value` line per state field.
 * String values are UTF-8 percent-encoded with only `A-Z`, `a-z`, `0-9`, `.`, `_` and `-` left
 * literal; `~` stands for a null value and an empty value is an empty string. Integers are
 * canonical decimal text; `~` stands for null. Decoding rejects an unknown header, unknown,
 * duplicate or missing keys, malformed escapes, non-canonical encodings and non-canonical integers,
 * so a corrupt journal is never partially recovered.
 */
internal object CompanionSetupJournalCodec {
    private const val HEADER = "tekit.companion.setup.journal/2"
    private const val NULL_VALUE = "~"

    private const val KEY_PRIVATE_DNS_MODE = "private_dns_mode"
    private const val KEY_PRIVATE_DNS_SPECIFIER = "private_dns_specifier"
    private const val KEY_MDMSERVICE_UID = "mdmservice_uid"

    private val KEYS = setOf(KEY_PRIVATE_DNS_MODE, KEY_PRIVATE_DNS_SPECIFIER, KEY_MDMSERVICE_UID)

    fun encode(state: CompanionSetupState): String = buildString {
        append(HEADER)
        field(KEY_PRIVATE_DNS_MODE, encodeText(state.privateDns.mode))
        field(KEY_PRIVATE_DNS_SPECIFIER, encodeText(state.privateDns.specifier))
        field(KEY_MDMSERVICE_UID, encodeInt(state.mdmserviceUid))
    }

    fun decode(text: String): CompanionSetupState {
        val lines = text.splitToSequence('\n').iterator()
        require(lines.next() == HEADER) { "unsupported setup journal header" }
        val fields = LinkedHashMap<String, String>()
        for ((index, line) in lines.withIndex()) {
            val separator = line.indexOf('=')
            if (separator <= 0) {
                throw IllegalArgumentException("malformed setup journal line ${index + 2}")
            }
            val key = line.substring(0, separator)
            if (key !in KEYS) {
                throw IllegalArgumentException("unknown setup journal key '$key'")
            }
            if (fields.put(key, line.substring(separator + 1)) != null) {
                throw IllegalArgumentException("duplicate setup journal key '$key'")
            }
        }
        val missing = KEYS.firstOrNull { it !in fields }
        if (missing != null) {
            throw IllegalArgumentException("missing setup journal key '$missing'")
        }
        return CompanionSetupState(
            privateDns = PrivateDnsState(
                mode = decodeText(KEY_PRIVATE_DNS_MODE, fields.getValue(KEY_PRIVATE_DNS_MODE)),
                specifier = decodeText(
                    KEY_PRIVATE_DNS_SPECIFIER,
                    fields.getValue(KEY_PRIVATE_DNS_SPECIFIER),
                ),
            ),
            mdmserviceUid = decodeInt(KEY_MDMSERVICE_UID, fields.getValue(KEY_MDMSERVICE_UID)),
        )
    }

    private fun StringBuilder.field(key: String, value: String) {
        append('\n').append(key).append('=').append(value)
    }

    private fun encodeText(value: String?): String {
        if (value == null) {
            return NULL_VALUE
        }
        val output = StringBuilder()
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val unsigned = byte.toInt() and 0xFF
            val char = unsigned.toChar()
            if (unsigned < 0x80 && isLiteral(char)) {
                output.append(char)
            } else {
                output.append('%')
                output.append(HEX[(unsigned shr 4) and 0xF])
                output.append(HEX[unsigned and 0xF])
            }
        }
        return output.toString()
    }

    private fun decodeText(key: String, token: String): String? {
        if (token == NULL_VALUE) {
            return null
        }
        val bytes = ByteArrayOutputStream()
        var index = 0
        while (index < token.length) {
            val char = token[index]
            if (char == '%') {
                if (index + 2 >= token.length) {
                    throw IllegalArgumentException("$key has a truncated escape")
                }
                val high = hex(token[index + 1])
                    ?: throw IllegalArgumentException("$key has an invalid escape")
                val low = hex(token[index + 2])
                    ?: throw IllegalArgumentException("$key has an invalid escape")
                bytes.write((high shl 4) or low)
                index += 3
            } else {
                if (char.code >= 0x80 || !isLiteral(char)) {
                    throw IllegalArgumentException("$key has an unescaped character")
                }
                bytes.write(char.code)
                index += 1
            }
        }
        val decoded = String(bytes.toByteArray(), Charsets.UTF_8)
        if (encodeText(decoded) != token) {
            throw IllegalArgumentException("$key is not canonically encoded")
        }
        return decoded
    }

    private fun isLiteral(char: Char): Boolean =
        char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' ||
            char == '.' || char == '_' || char == '-'

    private fun hex(char: Char): Int? = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> null
    }

    private fun encodeInt(value: Int?): String = value?.toString() ?: NULL_VALUE

    private fun decodeInt(key: String, token: String): Int? {
        if (token == NULL_VALUE) {
            return null
        }
        val value = token.toIntOrNull()
            ?: throw IllegalArgumentException("$key is not an integer")
        if (value.toString() != token) {
            throw IllegalArgumentException("$key is not canonically encoded")
        }
        return value
    }

    private const val HEX = "0123456789ABCDEF"
}
