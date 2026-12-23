package com.example.movix.history

import android.content.Context

/**
 * Minute à laquelle on s'est arrêté, pour chaque film et chaque épisode
 * (SharedPreferences, une clé par vidéo : "position:durée:date").
 */
object WatchProgress {

    /** [positionMs] = 0 : à relancer du début (vidéo terminée ou « recommencer »). */
    data class Progress(val positionMs: Long, val durationMs: Long)

    private const val PREFS = "movix_progress"
    private const val MAX_ENTRIES = 500

    /** En dessous, on considère que la lecture n'a pas vraiment commencé. */
    private const val MIN_POSITION_MS = 10_000L

    /** Au-delà (générique de fin), la vidéo est considérée comme terminée. */
    private const val FINISHED_RATIO = 0.95

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, 0)

    private fun key(tmdbId: Long, isTv: Boolean, season: Int?, episode: Int?): String? = when {
        tmdbId <= 0 -> null // TV en direct
        !isTv -> "movie-$tmdbId"
        season == null || episode == null || season < 0 || episode < 0 -> null
        else -> "tv-$tmdbId-$season-$episode"
    }

    fun get(ctx: Context, tmdbId: Long, isTv: Boolean, season: Int?, episode: Int?): Progress? {
        val k = key(tmdbId, isTv, season, episode) ?: return null
        val parts = prefs(ctx).getString(k, null)?.split(':') ?: return null
        val pos = parts.getOrNull(0)?.toLongOrNull() ?: return null
        return Progress(pos, parts.getOrNull(1)?.toLongOrNull() ?: 0)
    }

    /** Enregistre la position ; la remet à zéro si la vidéo est terminée. */
    fun save(
        ctx: Context, tmdbId: Long, isTv: Boolean, season: Int?, episode: Int?,
        positionMs: Long, durationMs: Long
    ) {
        val k = key(tmdbId, isTv, season, episode) ?: return
        if (positionMs < MIN_POSITION_MS) return
        val p = prefs(ctx)
        if (durationMs > 0 && positionMs >= durationMs * FINISHED_RATIO) {
            restart(ctx, tmdbId, isTv, season, episode)
            return
        }
        val edit = p.edit()
        if (!p.contains(k)) {
            val all = p.all
            if (all.size >= MAX_ENTRIES) {
                all.entries.minByOrNull { it.value.toString().substringAfterLast(':').toLongOrNull() ?: 0 }
                    ?.let { edit.remove(it.key) }
            }
        }
        edit.putString(k, "$positionMs:${durationMs.coerceAtLeast(0)}:${System.currentTimeMillis()}").apply()
    }

    /**
     * La prochaine lecture partira du début. On garde une entrée à 0 plutôt que
     * de l'effacer : certains lecteurs web ont leur propre reprise, à annuler.
     */
    fun restart(ctx: Context, tmdbId: Long, isTv: Boolean, season: Int?, episode: Int?) {
        val k = key(tmdbId, isTv, season, episode) ?: return
        prefs(ctx).edit().putString(k, "0:0:${System.currentTimeMillis()}").apply()
    }

    fun clearAll(ctx: Context) = prefs(ctx).edit().clear().apply()

    /** 1394000 → "23:14", 3734000 → "1:02:14". */
    fun format(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
    }
}
