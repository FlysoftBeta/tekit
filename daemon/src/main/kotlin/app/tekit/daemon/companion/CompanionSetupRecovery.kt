package app.tekit.daemon.companion

import java.io.ByteArrayOutputStream

/**
 * The `Settings.Global` key that holds the operation journal for the forced-offline/pre-install
 * protection window. The main-user settings scope stores it; it is transient operation recovery,
 * not product state.
 */
internal const val COMPANION_SETUP_JOURNAL_KEY = "tekit_companion_setup_journal"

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
    const val FORMAT = "tekit.companion.setup.journal"
    const val VERSION = 1

    private const val HEADER = "$FORMAT/$VERSION"
    private const val NULL_VALUE = "~"

    private const val KEY_PRIVATE_DNS_MODE = "private_dns_mode"
    private const val KEY_PRIVATE_DNS_SPECIFIER = "private_dns_specifier"
    private const val KEY_ALWAYS_ON_VPN_APP = "always_on_vpn_app"
    private const val KEY_ALWAYS_ON_VPN_LOCKDOWN = "always_on_vpn_lockdown"
    private const val KEY_CONFIRM_DIALOG_STATE = "confirm_dialog_state"
    private const val KEY_MDMSERVICE_UID = "mdmservice_uid"
    private const val KEY_MDMSERVICE_APP_OP_MODE = "mdmservice_app_op_mode"

    private val KEYS = setOf(
        KEY_PRIVATE_DNS_MODE,
        KEY_PRIVATE_DNS_SPECIFIER,
        KEY_ALWAYS_ON_VPN_APP,
        KEY_ALWAYS_ON_VPN_LOCKDOWN,
        KEY_CONFIRM_DIALOG_STATE,
        KEY_MDMSERVICE_UID,
        KEY_MDMSERVICE_APP_OP_MODE,
    )

    fun encode(state: CompanionSetupState): String = buildString {
        append(HEADER)
        field(KEY_PRIVATE_DNS_MODE, encodeText(state.privateDns.mode))
        field(KEY_PRIVATE_DNS_SPECIFIER, encodeText(state.privateDns.specifier))
        field(KEY_ALWAYS_ON_VPN_APP, encodeText(state.vpn.alwaysOnApp))
        field(KEY_ALWAYS_ON_VPN_LOCKDOWN, encodeText(state.vpn.alwaysOnLockdown))
        field(KEY_CONFIRM_DIALOG_STATE, encodeInt(state.vpn.confirmDialogState))
        field(KEY_MDMSERVICE_UID, encodeInt(state.vpn.mdmserviceUid))
        field(KEY_MDMSERVICE_APP_OP_MODE, encodeInt(state.vpn.mdmserviceAppOpMode))
    }

    fun decode(text: String): CompanionSetupState {
        val lines = text.split('\n')
        if (lines.firstOrNull() != HEADER) {
            throw IllegalArgumentException("unsupported setup journal header")
        }
        val fields = LinkedHashMap<String, String>()
        for (index in 1 until lines.size) {
            val line = lines[index]
            val separator = line.indexOf('=')
            if (separator <= 0) {
                throw IllegalArgumentException("malformed setup journal line ${index + 1}")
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
            vpn = VpnSetupState(
                alwaysOnApp = decodeText(
                    KEY_ALWAYS_ON_VPN_APP,
                    fields.getValue(KEY_ALWAYS_ON_VPN_APP),
                ),
                alwaysOnLockdown = decodeText(
                    KEY_ALWAYS_ON_VPN_LOCKDOWN,
                    fields.getValue(KEY_ALWAYS_ON_VPN_LOCKDOWN),
                ),
                confirmDialogState = decodeInt(
                    KEY_CONFIRM_DIALOG_STATE,
                    fields.getValue(KEY_CONFIRM_DIALOG_STATE),
                ),
                mdmserviceUid = decodeInt(KEY_MDMSERVICE_UID, fields.getValue(KEY_MDMSERVICE_UID)),
                mdmserviceAppOpMode = decodeInt(
                    KEY_MDMSERVICE_APP_OP_MODE,
                    fields.getValue(KEY_MDMSERVICE_APP_OP_MODE),
                ),
            ),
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
