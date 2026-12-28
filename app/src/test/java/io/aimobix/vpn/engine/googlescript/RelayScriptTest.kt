package io.aimobix.vpn.engine.googlescript

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.io.File

class RelayScriptTest {
    private val source = File("src/main/assets/googlescript_relay.gs").readText()

    @Test fun generatedKeyIsUniqueAndCopiedExactly() {
        val key = RelayScript.newKey()
        assertTrue(key.matches(Regex("[a-f0-9]{48}")))
        assertNotEquals(key, RelayScript.newKey())
        val script = RelayScript.render(source, key)
        assertEquals("var AUTH_KEY = '$key';", script.lineSequence().first())
        assertEquals(source.substringAfter('\n'), script.substringAfter('\n'))
        assertEquals(script, RelayScript.render(source, key))
    }

    @Test fun existingKeySurvivesQuotingAndUnicode() {
        val key = "a'\\\";\n\u2028رمز ۱۲۳*/"
        val line = RelayScript.render(source, key).lineSequence().first()
        val literal = line.removePrefix("var AUTH_KEY = '").removeSuffix("';")
        assertFalse(literal.contains("'"))
        assertFalse(literal.contains("*/"))
        assertEquals(key, JSONObject("{\"k\":\"$literal\"}").getString("k"))
    }

    @Test fun refusesUnconfiguredOrChangedTemplates() {
        for (invalid in listOf("", " ", "CHANGE_ME_TO_A_STRONG_SECRET")) {
            assertTrue(runCatching { RelayScript.render(source, invalid) }.isFailure)
        }
        assertTrue(runCatching { RelayScript.render("invalid", "test") }.isFailure)
    }
}
