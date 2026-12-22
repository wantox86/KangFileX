package com.wantox86.kangfilex.presentation.ui.components

import com.wantox86.kangfilex.domain.vfs.HostKeyPrompt
import org.junit.Assert.assertEquals
import org.junit.Test

class HostKeyFieldsTest {

    @Test
    fun changedKeyPairsEachTypeWithItsOwnFingerprint() {
        val prompt = HostKeyPrompt(
            "h", 22, "ecdsa-sha2-nistp256", "SHA256:new",
            previousKeyType = "ssh-ed25519", previousFingerprint = "SHA256:old"
        )
        assertEquals(
            listOf(
                "Tipe key LAMA" to "ssh-ed25519",
                "Fingerprint LAMA" to "SHA256:old",
                "Tipe key BARU" to "ecdsa-sha2-nistp256",
                "Fingerprint BARU" to "SHA256:new"
            ),
            hostKeyFields(prompt)
        )
    }

    @Test
    fun newHostShowsSingleTypeAndFingerprint() {
        assertEquals(
            listOf("Tipe key" to "ssh-ed25519", "Fingerprint SHA-256" to "SHA256:abc"),
            hostKeyFields(HostKeyPrompt("h", 22, "ssh-ed25519", "SHA256:abc"))
        )
    }
}
