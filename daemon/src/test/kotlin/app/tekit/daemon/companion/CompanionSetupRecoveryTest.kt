package app.tekit.daemon.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionSetupRecoveryTest {
    @Test
    fun roundTripsEveryCapturedField() {
        val state = CompanionSetupState(
            privateDns = PrivateDnsState(mode = "hostname", specifier = "dns.example.test"),
            vpn = VpnSetupState(
                alwaysOnApp = "com.example.vpn",
                alwaysOnLockdown = "1",
                confirmDialogState = 2,
                mdmserviceUid = 10_050,
                mdmserviceAppOpMode = -1,
            ),
        )

        val encoded = CompanionSetupJournalCodec.encode(state)

        assertEquals(
            "tekit.companion.setup.journal/1",
            encoded.lineSequence().first(),
        )
        assertEquals(8, encoded.lines().size)
        assertEquals(state, CompanionSetupJournalCodec.decode(encoded))
    }

    @Test
    fun roundTripsNullValuesAndDistinguishesAnEmptyString() {
        val nulls = CompanionSetupState(
            privateDns = PrivateDnsState(mode = null, specifier = null),
            vpn = VpnSetupState(
                alwaysOnApp = null,
                alwaysOnLockdown = null,
                confirmDialogState = null,
                mdmserviceUid = null,
                mdmserviceAppOpMode = null,
            ),
        )

        val empty = CompanionSetupState(
            privateDns = PrivateDnsState(mode = "", specifier = ""),
            vpn = VpnSetupState(
                alwaysOnApp = "",
                alwaysOnLockdown = "",
                confirmDialogState = 0,
                mdmserviceUid = 0,
                mdmserviceAppOpMode = 0,
            ),
        )

        val encodedNulls = CompanionSetupJournalCodec.encode(nulls)
        val encodedEmpty = CompanionSetupJournalCodec.encode(empty)

        assertEquals(nulls, CompanionSetupJournalCodec.decode(encodedNulls))
        assertEquals(empty, CompanionSetupJournalCodec.decode(encodedEmpty))
        assertTrue(encodedNulls.contains("private_dns_mode=~\n"))
        assertTrue(encodedEmpty.contains("private_dns_mode=\n"))
        assertFalse(encodedNulls == encodedEmpty)
    }

    @Test
    fun escapesSpecialCharactersAndRoundTripsThem() {
        val specifier = "line1\nline2\r key=value%25~ \u00e9\u4e2d\ud83d\ude00"
        val state = CompanionSetupState(
            privateDns = PrivateDnsState(mode = "hostname", specifier = specifier),
            vpn = VpnSetupState(
                alwaysOnApp = "com.example.vpn\nwith=odd%chars",
                alwaysOnLockdown = "~",
                confirmDialogState = Int.MIN_VALUE,
                mdmserviceUid = Int.MAX_VALUE,
                mdmserviceAppOpMode = 0,
            ),
        )

        val encoded = CompanionSetupJournalCodec.encode(state)

        assertEquals(8, encoded.lines().size)
        assertTrue(encoded.contains("%0A"))
        assertTrue(encoded.contains("%0D"))
        assertTrue(encoded.contains("%3D"))
        assertTrue(encoded.contains("%25"))
        assertTrue(encoded.contains("%7E"))
        assertEquals(state, CompanionSetupJournalCodec.decode(encoded))
    }

    @Test
    fun acceptsFieldsInAnyOrderButRejectsMissingAndUnknownOnes() {
        val state = CompanionSetupState(
            privateDns = PrivateDnsState(mode = "off", specifier = null),
            vpn = VpnSetupState(
                alwaysOnApp = null,
                alwaysOnLockdown = null,
                confirmDialogState = null,
                mdmserviceUid = null,
                mdmserviceAppOpMode = null,
            ),
        )
        val lines = CompanionSetupJournalCodec.encode(state).lines()
        val reordered = listOf(lines.first()) + lines.drop(1).reversed()

        assertEquals(state, CompanionSetupJournalCodec.decode(reordered.joinToString("\n")))

        assertRejected(lines.dropLast(1).joinToString("\n"))
        assertRejected((lines + "unknown_key=1").joinToString("\n"))
        assertRejected((lines + lines.last()).joinToString("\n"))
    }

    @Test
    fun rejectsUnsupportedFormatsAndMalformedValues() {
        val valid = CompanionSetupJournalCodec.encode(
            CompanionSetupState(
                privateDns = PrivateDnsState(mode = "hostname", specifier = "dns.example.test"),
                vpn = VpnSetupState(
                    alwaysOnApp = "com.example.vpn",
                    alwaysOnLockdown = "1",
                    confirmDialogState = 0,
                    mdmserviceUid = 10_050,
                    mdmserviceAppOpMode = 0,
                ),
            ),
        )

        assertRejected("")
        assertRejected(valid.replaceFirst("journal/1", "journal/2"))
        assertRejected(valid.replaceFirst("journal/1", "other/1"))
        assertRejected(valid + "\n")
        assertRejected(valid.replace("private_dns_mode=hostname", "private_dns_mode"))
        assertRejected(valid.replace("private_dns_mode=hostname", "=hostname"))
        assertRejected(valid.replace("private_dns_mode=hostname", "private_dns_mode=a b"))
        assertRejected(valid.replace("private_dns_mode=hostname", "private_dns_mode=host%2"))
        assertRejected(valid.replace("private_dns_mode=hostname", "private_dns_mode=host%ZG"))
        assertRejected(valid.replace("private_dns_mode=hostname", "private_dns_mode=host%6e"))
        assertRejected(valid.replace("confirm_dialog_state=0", "confirm_dialog_state=abc"))
        assertRejected(valid.replace("confirm_dialog_state=0", "confirm_dialog_state=00"))
        assertRejected(valid.replace("mdmservice_uid=10050", "mdmservice_uid=-0"))
    }

    private fun assertRejected(text: String) {
        val accepted = try {
            CompanionSetupJournalCodec.decode(text)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
        assertFalse("decoded a malformed journal: $text", accepted)
    }
}
