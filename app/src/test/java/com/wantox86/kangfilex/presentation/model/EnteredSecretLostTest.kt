package com.wantox86.kangfilex.presentation.model

import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnteredSecretLostTest {

    private fun EnteredSecretMarks.lost(
        usesKey: Boolean = false,
        anonymous: Boolean = false,
        password: String = "",
        keyPresent: Boolean = false,
        passphrase: String = ""
    ) = isLost(anonymous, usesKey, password, keyPresent, passphrase)

    /** Recreate: hanya bit penanda yang bertahan; semua nilai secret kosong lagi. */
    private fun EnteredSecretMarks.recreated() = EnteredSecretMarks.fromBits(toBits())

    @Test
    fun repickingKeyAfterRecreateStillRequiresPassphrase() {
        val typed = EnteredSecretMarks().onKeyPicked().onPassphraseChanged("rahasia")
        assertFalse(typed.lost(usesKey = true, keyPresent = true, passphrase = "rahasia"))

        val repicked = typed.recreated().onKeyPicked()

        assertTrue(repicked.lost(usesKey = true, keyPresent = true))
        val retyped = repicked.onPassphraseChanged("rahasia")
        assertFalse(retyped.lost(usesKey = true, keyPresent = true, passphrase = "rahasia"))
    }

    @Test
    fun typedSecretThatVanishedIsLost() {
        assertTrue(EnteredSecretMarks().onPasswordChanged("x").recreated().lost())
        assertTrue(EnteredSecretMarks().onPasswordChanged("   ").recreated().lost())
        assertTrue(EnteredSecretMarks().onKeyPicked().recreated().lost(usesKey = true))
    }

    @Test
    fun presentClearedOrNeverEnteredSecretIsNotLost() {
        assertFalse(EnteredSecretMarks().lost())
        assertFalse(EnteredSecretMarks().onPasswordChanged("x").lost(password = "x"))
        assertFalse(EnteredSecretMarks().onPasswordChanged("x").onPasswordChanged("").lost())
        assertFalse(EnteredSecretMarks().onKeyPicked().lost(usesKey = true, keyPresent = true))
    }

    @Test
    fun onlySecretOfTheActiveAuthMethodCounts() {
        assertFalse(EnteredSecretMarks(password = true).lost(usesKey = true))
        assertFalse(EnteredSecretMarks(key = true).lost())
        assertFalse(EnteredSecretMarks(password = true).lost(anonymous = true))
    }

    @Test
    fun warningDoesNotClaimOldSecretWhenANewKeyIsSelected() {
        val newKey = lostSecretWarning(usesKey = true, keyPresent = true, hasStoredSecret = true)
        assertTrue(newKey.contains("TANPA passphrase"))
        assertFalse(newKey.contains("LAMA"))
        assertTrue(lostSecretWarning(usesKey = true, keyPresent = false, hasStoredSecret = true).contains("LAMA"))
        assertTrue(lostSecretWarning(usesKey = false, keyPresent = false, hasStoredSecret = true).contains("LAMA"))
        assertFalse(lostSecretWarning(usesKey = false, keyPresent = false, hasStoredSecret = false).contains("LAMA"))
    }

    private fun input(protocol: ProtocolType, section: RootNetworkSection, anonymous: Boolean = false) =
        ServerFormInput(
            section = section, label = "l", host = "h", protocol = protocol, portText = "", shareName = "s",
            domain = "", anonymous = anonymous, username = "u", passiveMode = true, rootPath = "/",
            editingAuthType = AuthType.PASSWORD, passwordOnlyWhitespace = true
        )

    @Test
    fun whitespaceOnlyPasswordBlocksInsteadOfSilentlyKeepingTheOldOne() {
        val inputs = listOf(
            input(ProtocolType.FTP, RootNetworkSection.FTP),
            input(ProtocolType.SMB, RootNetworkSection.SMB),
            input(ProtocolType.SFTP, RootNetworkSection.SFTP)
        )
        inputs.forEach {
            assertEquals("Password hanya berisi spasi", ServerFormValidation.validate(it).password)
        }
        assertNull(
            ServerFormValidation.validate(input(ProtocolType.FTP, RootNetworkSection.FTP, anonymous = true)).password
        )
    }
}
