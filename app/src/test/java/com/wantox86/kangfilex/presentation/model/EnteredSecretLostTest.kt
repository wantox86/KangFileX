package com.wantox86.kangfilex.presentation.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnteredSecretLostTest {

    private fun lost(
        anonymous: Boolean = false,
        usesKey: Boolean = false,
        passwordEntered: Boolean = false,
        password: String = "",
        keyEntered: Boolean = false,
        keyPresent: Boolean = false,
        passphraseEntered: Boolean = false,
        passphrase: String = ""
    ) = isEnteredSecretLost(
        anonymous, usesKey, passwordEntered, password, keyEntered, keyPresent, passphraseEntered, passphrase
    )

    @Test
    fun typedPasswordThatVanishedIsLost() {
        assertTrue(lost(passwordEntered = true))
    }

    @Test
    fun passwordStillPresentOrNeverTypedIsNotLost() {
        assertFalse(lost(passwordEntered = true, password = "x"))
        assertFalse("kosong sengaja = pertahankan yang lama", lost())
    }

    @Test
    fun keyOrPassphraseThatVanishedIsLost() {
        assertTrue(lost(usesKey = true, keyEntered = true))
        assertTrue("key dipilih ulang, passphrase belum", lost(usesKey = true, keyPresent = true, passphraseEntered = true))
        assertFalse(lost(usesKey = true, keyEntered = true, keyPresent = true))
    }

    @Test
    fun onlySecretOfTheActiveAuthMethodCounts() {
        assertFalse(lost(usesKey = true, passwordEntered = true))
        assertFalse(lost(usesKey = false, keyEntered = true))
        assertFalse(lost(anonymous = true, passwordEntered = true))
    }
}
