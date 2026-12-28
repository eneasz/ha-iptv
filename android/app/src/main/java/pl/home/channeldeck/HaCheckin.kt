package pl.home.channeldeck

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

/**
 * The stick's own check-in with Home Assistant: send what changed here, get back what happened on the other sticks.
 * Signed with the pairing token, which is never sent; an answer that is not signed with it is ignored.
 *
 * Where Home Assistant is: the address it told us (or typed in Settings), else whatever announces itself on the network.
 */
class HaCheckin(private val ctx: Context, private val prefs: Prefs) {
    private val nudges = Channel<Unit>(Channel.CONFLATED)
    private var boot = ""; private var rev = -1L; private var sent = 0L
    private var found: String? = null
    /** Last successful check-in (ms, 0 = none since the app started) and why the latest attempt failed. */
    @Volatile var lastOk = 0L; private set
    @Volatile var problem: String? = null; private set

    fun nudge() { nudges.trySend(Unit) }

    /** Runs for the life of the screen: on every local change, and every half minute while the app is in front. */
    suspend fun run(active: () -> Boolean) {
        var wanted = true
        while (true) {
            if (prefs.paired && (wanted || active())) once()
            wanted = withTimeoutOrNull(30_000) { nudges.receive() } != null
            if (wanted) delay(500)      // let a burst of edits settle
        }
    }

    private suspend fun once() {
        val urls = listOfNotNull(prefs.haUrl.takeIf { it.isNotEmpty() }, found)
        for (u in urls) if (exchange(u)) return
        found = discover()
        found?.takeIf { it !in urls }?.let { if (exchange(it)) return }
        if (urls.isEmpty() && found == null) problem = "not found on this network  ·  type its address below"
    }

    private suspend fun exchange(base: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val sy = prefs.sync
            val upTo = sy.currentSeq()
            val nonce = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            val body = JSONObject().put("device", sy.deviceId).put("boot", boot).put("rev", rev).put("nonce", nonce)
                .put("entries", sy.delta(sent)).toString().toByteArray()
            val c = URL(base.trimEnd('/') + "/api/ha_iptv/checkin").openConnection() as HttpURLConnection
            c.connectTimeout = 5000; c.readTimeout = 15000; c.doOutput = true; c.requestMethod = "POST"; c.instanceFollowRedirects = false
            c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty(SIG, sign(body))
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            if (code != 200) { problem = if (code == 401) "Home Assistant does not recognise this TV  ·  pair it again" else "Home Assistant answered $code  ·  is HA IPTV up to date there?"; return@withContext false }
            val out = c.inputStream.use { it.readBytes() }
            if (!java.security.MessageDigest.isEqual(sign(nonce.toByteArray() + out).toByteArray(), (c.getHeaderField(SIG) ?: "").toByteArray())) { problem = "answer not signed by the paired Home Assistant"; return@withContext false }
            val o = JSONObject(String(out))
            o.optJSONObject("entries")?.let { sy.merge(it, skipKey = "np:${sy.deviceId}") }
            // a restarted Home Assistant gets everything again next time
            val newBoot = o.getString("boot")
            sent = if (boot.isNotEmpty() && newBoot != boot) 0L else upTo
            boot = newBoot; rev = o.getLong("rev")
            lastOk = System.currentTimeMillis(); problem = null
            true
        } catch (e: Exception) { problem = "cannot reach Home Assistant (${e.javaClass.simpleName})"; false }
    }

    private fun sign(data: ByteArray): String = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(prefs.token.toByteArray(), "HmacSHA256")); doFinal(data).joinToString("") { "%02x".format(it) }
    }

    /** Home Assistant announces itself as _home-assistant._tcp with its local address. */
    private suspend fun discover(): String? {
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
        var listener: NsdManager.DiscoveryListener? = null
        return try {
            withTimeoutOrNull(6000) {
                suspendCancellableCoroutine<String?> { cont ->
                    var resolving = false
                    val l = object : NsdManager.DiscoveryListener {
                        override fun onDiscoveryStarted(t: String) {}
                        override fun onDiscoveryStopped(t: String) {}
                        override fun onStartDiscoveryFailed(t: String, e: Int) { if (cont.isActive) cont.resume(null) }
                        override fun onStopDiscoveryFailed(t: String, e: Int) {}
                        override fun onServiceLost(i: NsdServiceInfo) {}
                        override fun onServiceFound(i: NsdServiceInfo) {
                            if (resolving) return
                            resolving = true
                            @Suppress("DEPRECATION")
                            nsd.resolveService(i, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(i: NsdServiceInfo, e: Int) { resolving = false }
                                override fun onServiceResolved(i: NsdServiceInfo) {
                                    val txt = i.attributes["internal_url"]?.let { String(it) }?.takeIf { it.startsWith("http") }
                                    @Suppress("DEPRECATION") val url = txt ?: i.host?.hostAddress?.let { "http://$it:${i.port}" }
                                    if (cont.isActive) cont.resume(url)
                                }
                            })
                        }
                    }
                    listener = l
                    nsd.discoverServices("_home-assistant._tcp.", NsdManager.PROTOCOL_DNS_SD, l)
                }
            }
        } catch (e: Exception) { null }
        finally { listener?.let { try { nsd.stopServiceDiscovery(it) } catch (e: Exception) { } } }
    }

    private companion object { const val SIG = "X-HaIptv-Sig" }
}
