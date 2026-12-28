package io.aimobix.vpn.engine.googlescript

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure normalization helpers — no Android framework involved. */
class GoogleScriptStoreTest {

    @Test
    fun deploymentIdFromFullExecUrl() {
        assertEquals(
            "AKfyc-abc_123-XYZ",
            GoogleScriptStore.normalizeDeploymentId("https://script.google.com/macros/s/AKfyc-abc_123-XYZ/exec"),
        )
    }

    @Test
    fun deploymentIdFromBareIdWithJunk() {
        assertEquals("AKfyc-abc_123", GoogleScriptStore.normalizeDeploymentId("  AKfyc-abc_123\n"))
    }

    @Test
    fun authKeyPersianDigitsAndQuotes() {
        assertEquals("۱۲۳ABCxyz", GoogleScriptStore.normalizeAuthKey("۱۲۳ABCxyz"))
        assertEquals("", GoogleScriptStore.normalizeAuthKey("  \n"))
        assertEquals("ab\"cd\\", GoogleScriptStore.normalizeAuthKey("ab\"cd\\"))
    }

    @Test
    fun frontDomainStripsSchemePathAndCase() {
        assertEquals("drive.google.com", GoogleScriptStore.normalizeFrontDomain("https://Drive.Google.com/path/to?q=1"))
        assertEquals("www.google.com", GoogleScriptStore.normalizeFrontDomain("www.google.com"))
        assertEquals("", GoogleScriptStore.normalizeFrontDomain("https://"))
    }

    @Test
    fun invalidSettingsCannotBecomeOtherDestinations() {
        assertEquals("", GoogleScriptStore.normalizeDeploymentId("https://example.org/macros/s/AKfyc123/exec"))
        assertEquals("", GoogleScriptStore.normalizeDeploymentId("AKfyc 123"))
        assertEquals("", GoogleScriptStore.normalizeFrontDomain("google.com.example.org"))
        assertEquals("", GoogleScriptStore.normalizeFrontDomain("https://a@www.google.com"))
        assertEquals(true, GoogleScriptStore.validPin(""))
        assertEquals(true, GoogleScriptStore.validPin("192.0.2.2"))
        assertEquals(false, GoogleScriptStore.validPin("192.0.2.299"))
        assertEquals(false, GoogleScriptStore.validPin("example.org"))
    }
}
