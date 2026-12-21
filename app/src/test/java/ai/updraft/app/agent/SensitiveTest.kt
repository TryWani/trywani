package ai.updraft.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Banking, password and authenticator apps: structure yes, values no. */
class SensitiveTest {

    @Test fun `well-known apps by package`() {
        listOf(
            "com.paypal.android.p2pmobile", "com.google.android.apps.walletnfcrel", "com.revolut.revolut",
            "com.squareup.cash", "com.chase.sig.android", "co.uk.getmondo", "com.phonepe.app",
            "com.x8bit.bitwarden", "com.google.android.apps.authenticator2", "com.azure.authenticator",
        ).forEach { assertTrue(it, Sensitive.isSensitive(it)) }
    }

    @Test fun `the long tail by word in package or name`() {
        assertTrue(Sensitive.isSensitive("com.example.mybank"))
        assertTrue(Sensitive.isSensitive("in.sbi.app", "SBI YONO Banking"))
        assertTrue(Sensitive.isSensitive("com.example.app", "Crypto Wallet"))
        assertTrue(Sensitive.isSensitive("com.samsung.android.spay", "Samsung Pay"))
        assertTrue(Sensitive.isSensitive("com.example.gpay"))
        assertTrue(Sensitive.isSensitive("com.example.paysafe"))
        assertTrue(Sensitive.isSensitive("com.example.app", "Password Vault"))
    }

    @Test fun `ordinary apps are not sensitive`() {
        assertFalse(Sensitive.isSensitive("com.spotify.music", "Spotify"))
        assertFalse(Sensitive.isSensitive("com.google.android.youtube", "YouTube"))
        assertFalse(Sensitive.isSensitive("com.android.settings", "Settings"))
        assertFalse(Sensitive.isSensitive("com.google.android.apps.photos", "Google Photos"))
        assertFalse(Sensitive.isSensitive("com.android.vending", "Google Play Store"))
        assertFalse(Sensitive.isSensitive("com.example.display", "Replay"))
        assertFalse(Sensitive.isSensitive(null))
    }

    @Test fun `long digit runs are masked, short numbers kept`() {
        assertEquals("Account [number]", Sensitive.mask("Account 12345678"))
        assertEquals("Card [number]", Sensitive.mask("Card 4111 1111 1111 1111"))
        assertEquals("Your code is [number]", Sensitive.mask("Your code is 482913"))
        assertEquals("Code [number]", Sensitive.mask("Code 482-913"))
        assertEquals("3 new messages", Sensitive.mask("3 new messages"))
        assertEquals("Send", Sensitive.mask("Send"))
    }

    @Test fun `amounts are masked`() {
        assertEquals("Balance [amount]", Sensitive.mask("Balance $1,234.56"))
        assertEquals("Balance [amount]", Sensitive.mask("Balance £12"))
        assertEquals("Paid [amount] to Bob", Sensitive.mask("Paid ₹500 to Bob"))
        assertEquals("Total [amount]", Sensitive.mask("Total 1.234,50 EUR"))
        assertEquals("Total [amount]", Sensitive.mask("Total 12,50 €"))
        assertEquals("Spent [amount] today", Sensitive.mask("Spent 42.10 today"))
        assertEquals("Saldo [amount]", Sensitive.mask("Saldo R$ 300,00"))
    }

    @Test fun `emails are masked`() {
        assertEquals("Signed in as [email]", Sensitive.mask("Signed in as jane.doe+bank@example.co.uk"))
    }

    @Test fun `ultra-sensitive apps and short secrets are masked`() {
        assertTrue(Sensitive.isUltraSensitive("com.x8bit.bitwarden"))
        assertTrue(Sensitive.isUltraSensitive("io.metamask"))
        assertTrue(Sensitive.isUltraSensitive("com.example.app", "My Password Vault"))
        assertFalse(Sensitive.isUltraSensitive("com.spotify.music", "Spotify"))
        assertEquals("CVV [number]", Sensitive.mask("CVV 123"))
        assertEquals("PIN: [number]", Sensitive.mask("PIN: 456"))
        assertEquals("Your OTP is [number] for login", Sensitive.maskCodes("Your OTP is 482913 for login"))
        assertEquals("Meeting at 1430 today", Sensitive.maskCodes("Meeting at 1430 today"))
    }
}
