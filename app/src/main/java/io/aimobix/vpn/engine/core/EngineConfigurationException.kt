package io.aimobix.vpn.engine.core

/**
 * A deterministic, user-fixable configuration problem: the method has no usable
 * config (empty cache), the selected tunnel type is not supported by this build,
 * or the bundled core is missing. Unlike a transient network drop, retrying can
 * never fix it — so the connect flow surfaces the message immediately instead of
 * burning through the automatic start-retry attempts.
 *
 * Kept as an [IllegalStateException] so existing catch sites and the error
 * transport behave exactly as before.
 */
class EngineConfigurationException(message: String) : IllegalStateException(message)
