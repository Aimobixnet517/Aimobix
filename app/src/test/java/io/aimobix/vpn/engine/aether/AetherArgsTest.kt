package io.aimobix.vpn.engine.aether

import io.aimobix.vpn.model.AetherSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AetherArgsTest {

    @Test
    fun `auto protocol walks masque to h2 to wireguard to gool in order`() {
        val ladder = AetherArgs.ladder("auto")
        assertEquals(
            listOf(
                listOf("--masque"),
                listOf("--masque", "--h2"),
                listOf("--wg"),
                listOf("--gool"),
            ),
            ladder,
        )
        assertEquals("masque", AetherArgs.label(ladder[0]))
        assertEquals("masque·h2", AetherArgs.label(ladder[1]))
        assertEquals("wg", AetherArgs.label(ladder[2]))
        assertEquals("gool", AetherArgs.label(ladder[3]))
    }

    @Test
    fun `a pinned protocol runs exactly one attempt`() {
        assertEquals(listOf(listOf("--wg")), AetherArgs.ladder("wg"))
        assertEquals(listOf(listOf("--masque")), AetherArgs.ladder("masque"))
        assertEquals(1, AetherArgs.ladder("mim").size)
    }

    @Test
    fun `defaults are the strongest Iran-ready flags`() {
        val args = AetherArgs.build(AetherSettings(), AetherArgs.ladder("auto")[0])
        // bind comes first so a stale listener is always visible in the argv
        assertEquals(listOf("--bind", "127.0.0.1:1819"), args.take(2))
        assertTrue("--fragment" in args)          // ClientHello splitting on by default
        assertTrue("--quick-reconnect" in args)   // last working gateway, no rescan
        assertTrue("-4" in args)                  // default scan family
        assertTrue("--balanced" in args)
        assertFalse("--noize" in args)            // off by default (engine picks per protocol)
        assertFalse("--ech" in args)
    }

    @Test
    fun `settings map 1 to 1 onto engine flags`() {
        val settings = AetherSettings(
            protocol = "auto",
            scanMode = "thorough",
            ipVersion = "dual",
            noize = "gfw",
            fragment = false,
            ech = true,
            quickReconnect = false,
            masqueSni = "www.cloudflare.com,chatgpt.com",
            exitLoc = "!IR",
        )
        val args = AetherArgs.build(settings, AetherArgs.ladder("auto")[1], listOf("9.9.9.9"))
        assertTrue("--h2" in args)
        assertTrue("--thorough" in args)
        assertTrue("--dual" in args)
        assertEquals(listOf("--noize", "gfw"), args.subList(args.indexOf("--noize"), args.indexOf("--noize") + 2))
        assertFalse("--fragment" in args)
        assertEquals(listOf("--ech", "auto"), args.subList(args.indexOf("--ech"), args.indexOf("--ech") + 2))
        assertTrue("--no-quick-reconnect" in args)
        assertEquals("www.cloudflare.com,chatgpt.com", args[args.indexOf("--masque-sni") + 1])
        assertEquals("!IR", args[args.indexOf("--exit-loc") + 1])
        assertEquals("9.9.9.9", args[args.indexOf("--dns") + 1])
    }

    @Test
    fun `blank optional values are never passed to the engine`() {
        val args = AetherArgs.build(
            AetherSettings(masqueSni = "  ", exitLoc = ""),
            AetherArgs.ladder("masque")[0],
            emptyList(),
        )
        assertFalse("--masque-sni" in args)
        assertFalse("--exit-loc" in args)
        assertFalse("--dns" in args)
    }

    @Test
    fun `a scan override wins for one ladder rung only`() {
        val settings = AetherSettings(scanMode = "thorough")
        val fast = AetherArgs.build(settings, AetherArgs.ladder("auto")[0], scanOverride = "turbo")
        assertTrue("--turbo" in fast)
        assertFalse("--thorough" in fast)
        // The saved mode still applies when nothing overrides it.
        val deep = AetherArgs.build(settings, AetherArgs.ladder("auto")[3])
        assertTrue("--thorough" in deep)
    }
}
