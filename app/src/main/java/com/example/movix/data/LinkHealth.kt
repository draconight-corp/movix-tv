package com.example.movix.data

import android.util.Log
import com.example.movix.PlayerLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Détection des liens morts : toutes les sources sont testées en parallèle
 * avant d'être proposées, et les mortes passent dans [DEAD_CATEGORY], en fin
 * de liste.
 *
 * Un lien n'est déclaré mort que sur une preuve claire (404, « Video not
 * found », domaine disparu…). Dans le doute (timeout, 403 anti-robot…) il
 * reste dans la liste normale.
 */
object LinkHealth {

    const val DEAD_CATEGORY = "Liens morts"

    /**
     * Vidéo en ligne, mais domaine bloqué par le DNS du FAI : le lecteur web
     * (WebView) n'utilise que le DNS système, il ne pourra pas l'ouvrir tant
     * que le « DNS privé » d'Android n'est pas activé.
     */
    const val BLOCKED_CATEGORY = "Bloqués par ta connexion (active le DNS privé)"

    private const val TAG = "LinkHealth"
    private const val TIMEOUT_MS = 5_000L
    private const val CACHE_MS = 30 * 60_000L
    private const val MAX_BODY = 64 * 1024L

    // Même identité que le lecteur web, pour recevoir la même page que lui
    private const val USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private sealed interface Verdict {
        /** [playerUrl] = adresse finale du lecteur (≠ du lien si SeekStreaming). */
        data class Alive(val playerUrl: String) : Verdict
        data object Dead : Verdict
        /** Domaine introuvable : mort, sauf si c'est la connexion qui est coupée. */
        data object NoSuchHost : Verdict
        data object Unknown : Verdict
    }

    private class Cached(val verdict: Verdict, val at: Long)

    private val cache = ConcurrentHashMap<String, Cached>()

    private val client: OkHttpClient by lazy {
        ApiClient.okHttp.newBuilder().callTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS).build()
    }

    /** Liens lisibles (ordre conservé), puis bloqués par le FAI, puis morts. */
    suspend fun sortOutDead(links: List<MovixLink>): List<MovixLink> = coroutineScope {
        val verdicts = links.map { link -> async { verdictFor(link.url) } }.awaitAll()
        val online = verdicts.any { it is Verdict.Alive || it is Verdict.Dead }
        val checked = links.zip(verdicts) { link, v ->
            when {
                v is Verdict.Alive -> link.copy(url = v.playerUrl)
                v is Verdict.Dead || (v is Verdict.NoSuchHost && online) ->
                    link.copy(category = DEAD_CATEGORY)
                else -> link
            }
        }
        val (dead, reachable) = checked.partition { it.isDead }
        val blockedHosts = reachable.filterNot { PlayerLauncher.isDirectStream(it.url) } // ExoPlayer a SmartDns
            .mapNotNull { it.url.toHttpUrlOrNull()?.host }.distinct()
            .map { host -> async(Dispatchers.IO) { host.takeIf(::isBlockedBySystemDns) } }
            .awaitAll().filterNotNull().toSet()
        val (blocked, playable) = reachable.partition { it.url.toHttpUrlOrNull()?.host in blockedHosts }
        Log.i(TAG, "${playable.size} liens OK, ${blocked.size} bloqués, ${dead.size} morts")
        playable + blocked.map { it.copy(category = BLOCKED_CATEGORY) } + dead
    }

    /** Les FAI répondent soit « domaine inconnu », soit une adresse bidon (127.0.0.1). */
    private fun isBlockedBySystemDns(host: String): Boolean = try {
        InetAddress.getAllByName(host).all { it.isLoopbackAddress || it.isAnyLocalAddress }
    } catch (_: UnknownHostException) {
        true
    }

    private suspend fun verdictFor(url: String): Verdict {
        cache[url]?.takeIf { System.currentTimeMillis() - it.at < CACHE_MS }?.let { return it.verdict }
        val verdict = withTimeoutOrNull(TIMEOUT_MS) {
            runInterruptible(Dispatchers.IO) {
                try {
                    check(url)
                } catch (_: UnknownHostException) {
                    Verdict.NoSuchHost
                } catch (e: Exception) {
                    Log.d(TAG, "Indéterminé ($e) : $url")
                    Verdict.Unknown
                }
            }
        } ?: Verdict.Unknown
        if (verdict is Verdict.Alive || verdict is Verdict.Dead) {
            cache[url] = Cached(verdict, System.currentTimeMillis())
        }
        return verdict
    }

    private class Page(val code: Int, val url: HttpUrl, val body: String) {
        val title: String = TITLE.find(body)?.groupValues?.get(1).orEmpty().trim()
    }

    private fun get(url: HttpUrl): Page {
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        return client.newCall(req).execute().use { r ->
            Page(r.code, r.request.url, r.peekBody(MAX_BODY).string())
        }
    }

    private fun check(url: String, followJsRedirect: Boolean = true): Verdict {
        val link = url.toHttpUrlOrNull() ?: return Verdict.Dead
        val page = get(link)
        if (page.code == 404 || page.code == 410) return Verdict.Dead
        if (page.code !in 200..299) return Verdict.Unknown
        if (saysDead(page)) return Verdict.Dead

        // SeekStreaming (embedseek / seekplayer / upns…) : la page répond
        // toujours 200, c'est son API qui sait si la vidéo existe encore. Elle
        // donne aussi l'adresse du vrai lecteur : on y va directement, sans
        // passer par la page intermédiaire et ses calques de pub.
        val seekId = link.fragment
        if (!seekId.isNullOrBlank() && SEEK_RESOLVE_PATH in page.body) {
            return checkSeek(link, seekId, url)
        }

        // Byse (ex-Filemoon) : page unique en JS, même principe
        if (page.title == "Byse Frontend") {
            val id = page.url.pathSegments.lastOrNull { it.isNotBlank() } ?: return Verdict.Unknown
            val details = get(
                page.url.newBuilder().encodedPath("/api/videos/$id/embed/details").query(null).build()
            )
            return if (details.code == 404) Verdict.Dead else Verdict.Alive(url)
        }

        // Voe & co : petite page « Redirecting… » vers un domaine miroir
        if (followJsRedirect && page.title.startsWith("Redirecting", ignoreCase = true)) {
            val target = JS_REDIRECT.find(page.body)?.groupValues?.get(1)
            if (target != null) {
                return if (check(target, followJsRedirect = false) is Verdict.Dead) Verdict.Dead
                else Verdict.Alive(url)
            }
        }
        return Verdict.Alive(url)
    }

    private fun checkSeek(link: HttpUrl, id: String, original: String): Verdict {
        val page = get(
            link.newBuilder().fragment(null).encodedPath(SEEK_RESOLVE_PATH).query(null)
                .addQueryParameter("file1", id)
                .addQueryParameter("host", link.host)
                .build()
        )
        if (page.code == 404) return Verdict.Dead
        val player = runCatching { JSONObject(page.body).optString("url") }.getOrNull()
        if (player.isNullOrBlank() || !player.startsWith("https://")) return Verdict.Unknown
        val target = check(player, followJsRedirect = false)
        return if (target is Verdict.Dead) target else Verdict.Alive(player)
    }

    /**
     * Page 200 qui annonce une vidéo supprimée. On ne lit le texte que des
     * toutes petites pages : les vrais lecteurs contiennent souvent ces mêmes
     * messages, cachés, prêts à être affichés en cas d'erreur.
     */
    private fun saysDead(page: Page): Boolean {
        if (DEAD_TEXT.containsMatchIn(page.title)) return true
        if (page.body.length < 20_000 && "domain is for sale" in page.body) return true
        return page.body.length < 2_000 && DEAD_TEXT.containsMatchIn(page.body)
    }

    private const val SEEK_RESOLVE_PATH = "/api/public/resolve"
    private val TITLE = Regex("(?is)<title[^>]*>(.*?)</title>")
    private val JS_REDIRECT = Regex("""location(?:\.href)?\s*=\s*['"](https?://[^'"]+)['"]""")
    private val DEAD_TEXT = Regex(
        "(?i)(video|file|page) (was |is )?not found|no longer available|(been|was) (deleted|removed)"
    )
}
