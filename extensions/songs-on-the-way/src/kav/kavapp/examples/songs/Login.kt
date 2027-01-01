package kav.kavapp.examples.songs

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

// Signing in to Spotify in the phone's own browser, as Spotify's desktop app does: OAuth with PKCE, the answer caught on
// a port of the phone's own. The rider's password is typed on Spotify's page only. No Android in it.

/** Where the sign-in is kept, sealed (Keys.kt). null: signed out. */
interface Vault {
    fun load(): String?
    fun save(value: String?)
}

const val CLIENT = "65b708073fc0480ea92a077233ca87bd"
const val AGENT = "Spotify/129500453 Linux/0"
private const val PORT = 8898
private const val BACK = "http://127.0.0.1:$PORT/login"
private const val TOKENS = "https://accounts.spotify.com/api/token"

/** Spotify said the sign-in is over: only a new one helps. */
class Refused : IOException("invalid_grant")

/** signedIn and signOut never wait, so Kav's main thread may call them; token() waits for the network. */
class Login(private val vault: Vault) {
    private class Grant(val refresh: String, val access: String, val until: Long)

    private val grant = AtomicReference(vault.load()?.let { runCatching { JSONObject(it) }.getOrNull() }
        ?.let { Grant(it.optString("refresh"), it.optString("access"), it.optLong("until")) }?.takeIf { it.refresh.isNotEmpty() })
    private val renewing = Any()

    /** What Spotify, the browser or the network said the last time something failed. Never a token. */
    @Volatile var why = ""
        private set

    val signedIn get() = grant.get() != null

    /** The token for a call, a new one when the last has run out or was turned down (stale). null: signed out. */
    fun token(stale: String? = null): String? {
        fun good() = grant.get()?.takeIf { it.access.isNotEmpty() && it.access != stale && System.currentTimeMillis() < it.until }
        good()?.let { return it.access }
        synchronized(renewing) {
            good()?.let { return it.access }
            val g = grant.get() ?: return null
            val new = try { take(mapOf("client_id" to CLIENT, "grant_type" to "refresh_token", "refresh_token" to g.refresh), g.refresh) }
                catch (e: Refused) { null }
            // Signed out while Spotify was asked: it stays so, whatever came back.
            if (!grant.compareAndSet(g, new)) return null
            keep()
            return new?.access
        }
    }

    fun signOut() { grant.set(null); Thread(::keep).start() }

    // What's kept is always what is so now, one writer at a time: the last one to write can't bring back an older sign-in.
    private fun keep() = synchronized(vault) {
        vault.save(grant.get()?.let { JSONObject().put("refresh", it.refresh).put("access", it.access).put("until", it.until).toString() })
    }

    // A new token may bring a new refresh token, and then the old one is over: it's kept (keep) before the token is used.
    private fun take(form: Map<String, String>, refresh: String): Grant {
        val r = request("POST", TOKENS, mapOf("Content-Type" to "application/x-www-form-urlencoded", "User-Agent" to AGENT),
            form.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }.toByteArray())
        if (!r.ok) {
            // Only the error's own name and words are told on: an answer may hold a token.
            val j = runCatching { JSONObject(r.text) }.getOrNull()
            val name = j?.optString("error").orEmpty().take(40)
            why = "accounts.spotify.com ${r.status} $name ${j?.optString("error_description").orEmpty().take(80)}".trim()
            // Anything else may pass: too many requests, a server that's down, a network that wants a page of its own first.
            if (name == "invalid_grant") throw Refused()
            throw IOException(why)
        }
        val j = try { JSONObject(r.text).also { it.getString("access_token") } } catch (e: JSONException) { why = "accounts.spotify.com ${r.status} with no token in it"; throw IOException(why) }
        return Grant(j.optString("refresh_token").ifEmpty { refresh }, j.getString("access_token"),
            System.currentTimeMillis() + (j.optLong("expires_in", 3600) - 60) * 1000)
    }

    /** A sign-in begun: the port is held from now until it ends. Throws when another app has the port. */
    fun begin(): Attempt = Attempt()

    inner class Attempt {
        private val verifier = random(48)
        private val state = random(18)
        private val door = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 4) }

        /** The browser came back: from here on only Spotify's word is waited for. */
        @Volatile var back = false
            private set
        /** The sign-in failed on the network, not on the rider's or Spotify's no. */
        @Volatile var offline = false
            private set

        val url = "https://accounts.spotify.com/authorize?client_id=$CLIENT&response_type=code&redirect_uri=${URLEncoder.encode(BACK, "UTF-8")}" +
            "&code_challenge_method=S256&code_challenge=${b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))}" +
            "&state=$state&scope=streaming&show_dialog=true"

        fun cancel() { runCatching { door.close() } }

        /** Waits for the browser to come back, ten minutes at most, and signs in. page: what the browser then shows. */
        fun finish(page: (Boolean) -> String): Boolean {
            val end = System.currentTimeMillis() + 10 * 60_000
            try {
                while (true) {
                    val left = end - System.currentTimeMillis()
                    if (left <= 0) { why = "no answer from the page in ten minutes"; return false }
                    door.soTimeout = left.toInt()
                    val s = try { door.accept() } catch (e: SocketTimeoutException) { why = "no answer from the page in ten minutes"; return false }
                    s.use {
                        // A browser says what it wants at once; anything slower isn't it, and mustn't hold the door.
                        it.soTimeout = 5000
                        val line = runCatching { it.getInputStream().bufferedReader().readLine() }.getOrNull().orEmpty().take(8192)
                        val code = codeOf(line, state)
                        if (code == null) { answer(it, "404 Not Found", ""); return@use }
                        back = true
                        if (code.isEmpty()) why = "the page answered: " + (Regex("[?&]error=([A-Za-z_]{1,40})").find(line)?.groupValues?.get(1) ?: "no code")
                        val done = code.isNotEmpty() && exchange(code)
                        answer(it, "200 OK", page(done))
                        return done
                    }
                }
            } catch (e: IOException) { return false } finally { cancel() }
        }

        // A network that fails for a moment doesn't cost the rider the whole sign-in: the code is good for some minutes.
        private fun exchange(code: String): Boolean {
            val end = System.currentTimeMillis() + 30_000
            for (again in 0..2) try {
                if (System.currentTimeMillis() > end) return false
                if (again > 0) Thread.sleep(1500)
                offline = false
                val g = take(mapOf("client_id" to CLIENT, "grant_type" to "authorization_code", "code" to code, "redirect_uri" to BACK, "code_verifier" to verifier), "")
                // Given up meanwhile: then nobody is signed in.
                if (door.isClosed) return false
                grant.set(g); keep()
                return true
            } catch (e: Refused) { return false } catch (e: Exception) { offline = true; if (why.isEmpty() || e.message != why) why = "accounts.spotify.com ${e.javaClass.simpleName}: ${e.message}" }
            return false
        }

        private fun answer(s: java.net.Socket, status: String, html: String) = runCatching {
            val b = html.toByteArray()
            s.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nConnection: close\r\nContent-Length: ${b.size}\r\n\r\n".toByteArray())
                write(b); flush()
            }
        }
    }
}

/** The code in the browser's request, "" when the rider said no, null when the request isn't this sign-in's. */
fun codeOf(line: String, state: String): String? {
    val target = line.split(' ').getOrNull(1) ?: return null
    if (target.substringBefore('?') != "/login") return null
    val q = target.substringAfter('?', "").split('&').associate { it.substringBefore('=') to runCatching { URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }.getOrDefault("") }
    if (q["state"] != state) return null
    return if ("error" in q) "" else q["code"]
}

private fun b64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
private fun random(n: Int) = b64(ByteArray(n).also { SecureRandom().nextBytes(it) })
