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
            mdmserviceUid = 10_050,
        )

        val encoded = CompanionSetupJournalCodec.encode(state)

        assertEquals(
            "tekit.companion.setup.journal/2",
            encoded.lineSequence().first(),
        )
        assertEquals(4, encoded.lines().size)
        assertEquals(CompanionSetupJournal(state), CompanionSetupJournalCodec.decode(encoded))
    }

    @Test
    fun roundTripsNullValuesAndDistinguishesAnEmptyString() {
        val nulls = CompanionSetupState(
            privateDns = PrivateDnsState(mode = null, specifier = null),
            mdmserviceUid = null,
        )

        val empty = CompanionSetupState(
            privateDns = PrivateDnsState(mode = "", specifier = ""),
            mdmserviceUid = 0,
        )

        val encodedNulls = CompanionSetupJournalCodec.encode(nulls)
        val encodedEmpty = CompanionSetupJournalCodec.encode(empty)

        assertEquals(CompanionSetupJournal(nulls), CompanionSetupJournalCodec.decode(encodedNulls))
        assertEquals(CompanionSetupJournal(empty), CompanionSetupJournalCodec.decode(encodedEmpty))
        assertTrue(encodedNulls.contains("private_dns_mode=~\n"))
        assertTrue(encodedEmpty.contains("private_dns_mode=\n"))
        assertFalse(encodedNulls == encodedEmpty)
    }

    @Test
    fun escapesSpecialCharactersAndRoundTripsThem() {
        val specifier = "line1\nline2\r key=value%25~ \u00e9\u4e2d\ud83d\ude00"
        val state = CompanionSetupState(
            privateDns = PrivateDnsState(mode = "hostname", specifier = specifier),
            mdmserviceUid = Int.MAX_VALUE,
        )

        val encoded = CompanionSetupJournalCodec.encode(state)

        assertEquals(4, encoded.lines().size)
        assertTrue(encoded.contains("%0A"))
        assertTrue(encoded.contains("%0D"))
        assertTrue(encoded.contains("%3D"))
        assertTrue(encoded.contains("%25"))
        assertTrue(encoded.contains("%7E"))
        assertEquals(CompanionSetupJournal(state), CompanionSetupJournalCodec.decode(encoded))
    }

    @Test
    fun acceptsFieldsInAnyOrderButRejectsMissingAndUnknownOnes() {
        val state = CompanionSetupState(
            privateDns = PrivateDnsState(mode = "off", specifier = null),
            mdmserviceUid = null,
        )
        val lines = CompanionSetupJournalCodec.encode(state).lines()
        val reordered = listOf(lines.first()) + lines.drop(1).reversed()

        assertEquals(CompanionSetupJournal(state), CompanionSetupJournalCodec.decode(reordered.joinToString("\n")))

        assertRejected(lines.dropLast(1).joinToString("\n"))
        assertRejected((lines + "unknown_key=1").joinToString("\n"))
        assertRejected((lines + lines.last()).joinToString("\n"))
    }

    @Test
    fun rejectsUnsupportedFormatsAndMalformedValues() {
        val valid = CompanionSetupJournalCodec.encode(
            CompanionSetupState(
                privateDns = PrivateDnsState(mode = "hostname", specifier = "dns.example.test"),
                mdmserviceUid = 10_050,
            ),
        )

        assertRejected("")
        assertRejected(valid.replaceFirst("journal/2", "journal/3"))
        assertRejected(valid.replaceFirst("journal/2", "other/2"))
        assertRejected(valid + "\n")
        assertRejected(valid.replace("private_dns_mode=hostname", "private_dns_mode"))
        assertRejected(valid.replace("private_dns_mode=hostname", "=hostname"))
        assertRejected(valid.replace("private_dns_mode=hostname", "private_dns_mode=a b"))
        assertRejected(valid.replace("private_dns_mode=hostname", "private_dns_mode=host%2"))
        assertRejected(valid.replace("private_dns_mode=hostname", "private_dns_mode=host%ZG"))
        assertRejected(valid.replace("private_dns_mode=hostname", "private_dns_mode=host%6e"))
        assertRejected(valid.replace("mdmservice_uid=10050", "mdmservice_uid=-0"))
    }

    @Test
    fun decodesVersionOneAndChecksProtectionWithoutRestoringVpnSettings() {
        val encoded = """
            tekit.companion.setup.journal/1
            private_dns_mode=hostname
            private_dns_specifier=dns.example.test
            always_on_vpn_app=com.example.vpn
            always_on_vpn_lockdown=1
            confirm_dialog_state=0
            mdmservice_uid=10050
            mdmservice_app_op_mode=0
        """.trimIndent()

        val journal = CompanionSetupJournalCodec.decode(encoded)

        assertEquals(
            CompanionSetupState(PrivateDnsState("hostname", "dns.example.test"), 10_050),
            journal.state,
        )
        val protection = checkNotNull(journal.vpnBeforeSetup)
        assertTrue(protection.canRestoreDns("com.example.vpn", currentLockdown = true))
        assertFalse(protection.canRestoreDns("com.example.vpn", currentLockdown = false))
        assertFalse(protection.canRestoreDns("com.example.other", currentLockdown = true))
        assertFalse(protection.canRestoreDns(null, currentLockdown = false))
        assertRejected(encoded.replace("confirm_dialog_state=0", "confirm_dialog_state=00"))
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
