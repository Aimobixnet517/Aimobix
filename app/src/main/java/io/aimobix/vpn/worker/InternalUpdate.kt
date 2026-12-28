package io.aimobix.vpn.worker

import io.aimobix.vpn.AimobixApp
import io.aimobix.vpn.engine.googlescript.FastGoogleDns
import io.aimobix.vpn.engine.proton.ProtonStore
import io.aimobix.vpn.engine.proton.ProtonApiClient
import io.aimobix.vpn.engine.tor.TorBridgeCatalog
import io.aimobix.vpn.mozilla.MozillaServerList
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

object InternalUpdate {
    private val lock = Mutex()
    private val client = OkHttpClient()
    private fun revision(repository: String, pinned: String): String {
        val request = Request.Builder().url("https://api.github.com/repos/$repository/commits/HEAD")
            .header("Accept", "application/vnd.github.sha").build()
        return client.newCall(request).execute().use {
            check(it.isSuccessful)
            val latest = it.body!!.string().trim()
            check(latest.matches(Regex("[0-9a-f]{40}")))
            if (latest == pinned) "همسان با منبع" else "نسخهٔ منبع متفاوت است (${latest.take(7)})"
        }
    }

    suspend fun run(app: AimobixApp) = lock.withLock {
        withContext(Dispatchers.IO) {
            suspend fun checkOne(title:String, action:suspend () -> String) = async {
                val status = try { action() }
                catch (e:CancellationException) { throw e }
                catch (_:Exception) { "ناموفق" }
                "$title — $status"
            }
            val results = listOf(
                checkOne("موتور موزیلا") { revision("armanlife/arman-vpn-client", "d42be7573ae36d512dd178b54b61304174a53c3e") },
                checkOne("موتور تور") { revision("guardianproject/tor-android", "a51d7e7ef9835258050644d33d27bcc7ccd34f21") },
                checkOne("OpenVPN") { revision("OpenVPN/openvpn3", "736792f13868fe0a387c98f531a965e16ff4f173") },
                checkOne("گوگل") { val count=FastGoogleDns.refresh(); check(count>0); "$count آدرس" },
                checkOne("موزیلا") { val count=MozillaServerList.refresh(app)?.size ?: 0; check(count>0); "$count سرور" },
                checkOne("تور") { val count=TorBridgeCatalog.refresh(app,null).updatedSources; check(count>0); "$count منبع" },
                checkOne("پروتون") {
                    ProtonStore.init(app)
                    val session=ProtonStore.getSession()
                    if (!session.isLoggedIn) "نیاز به ورود" else {
                        val sync=ProtonApiClient.syncAccountConfigs(session,app.preferencesStore.settings.value.protonSettings)
                        check(sync.ok)
                        "${sync.serverCount} سرور"
                    }
                },
                checkOne("لنترن") {
                    val manifest=app.engineUpdateRepository.syncDailyManifest()
                    check(manifest.lastCheckError==null)
                    if(manifest.hasNewerCommit) "نسخهٔ جدید" else "به‌روز"
                },
                checkOne("سایفون") {
                    val request=Request.Builder().url("https://api.github.com/repos/Psiphon-Labs/psiphon-tunnel-core/releases/latest").build()
                    client.newCall(request).execute().use {
                        check(it.isSuccessful)
                        val latest=JSONObject(it.body!!.string()).getString("tag_name")
                        "نصب‌شده v2.0.44 • آخرین $latest"
                    }
                }
            ).awaitAll().joinToString("\n")
            app.getSharedPreferences("updates",0).edit().putString("report",results).apply()
            results
        }
    }
}
