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
        assertEquals("AKfyc-abc", GoogleScriptStore.normalizeDeploymentId("AKfyc-abc!!"))
    }

    @Test
    fun authKeyPersianDigitsAndQuotes() {
        assertEquals("123ABCxyz", GoogleScriptStore.normalizeAuthKey("۱۲۳ABCxyz"))
        assertEquals("", GoogleScriptStore.normalizeAuthKey("  \n"))
        assertEquals("abcd", GoogleScriptStore.normalizeAuthKey("ab\"cd\\"))
    }

    @Test
    fun frontDomainStripsSchemePathAndCase() {
        assertEquals("drive.google.com", GoogleScriptStore.normalizeFrontDomain("https://Drive.Google.com/path/to?q=1"))
        assertEquals("www.google.com", GoogleScriptStore.normalizeFrontDomain("www.google.com"))
        assertEquals("", GoogleScriptStore.normalizeFrontDomain("https://"))
    }
}
