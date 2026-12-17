/**
 * Sonify (C) 2026
 * Based on Metrolist (GPL-3.0). Licensed under GPL-3.0.
 *
 * SmartNextPicker: picks the next song so it matches the VIBE of what the user is listening to,
 * instead of random songs. It learns from:
 *   - what the user played (finished = good, skipped early = bad, liked = very good)
 *   - what the user searched
 *   - the current (seed) song: artist, title words, language/script, length
 *
 * Self-contained: only needs a Context. Does not depend on any other Sonify/Metrolist class.
 *
 * HOW TO USE (3 hooks):
 *   val picker = SmartNextPicker(context)                       // create once (service / singleton)
 *
 *   picker.onSearch(query)                                      // when user submits a search
 *   picker.onPlayed(song, playedMs, liked = false)              // when a song ends / is skipped / changed
 *   picker.onLiked(song)                                        // when user taps the heart
 *
 *   // When the queue needs a next song (autoplay / radio / "next"):
 *   val next = picker.pickNext(current, candidates, queueIds)   // candidates = related/radio list
 *
 *   // Home "shuffle" button:
 *   val ordered = picker.smartShuffle(songs, current)
 */

package com.metrolist.music.playback

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.tanh
import kotlin.random.Random

/** Minimal song description. Map your own MediaMetadata / SongItem into this. */
data class SmartSong(
    val id: String,
    val title: String,
    val artist: String,
    val durationMs: Long = 0L,
)

class SmartNextPicker(
    context: Context,
    private val random: Random = Random.Default,
) {
    private val prefs = context.applicationContext.getSharedPreferences("smart_next", Context.MODE_PRIVATE)
    private val lock = Any()

    private data class Event(
        val id: String,
        val title: String,
        val artist: String,
        val time: Long,
        val completion: Float, // 0..1
        val liked: Boolean,
    ) {
        val skipped: Boolean get() = completion < SKIP_COMPLETION && !liked
    }

    private data class Search(val query: String, val time: Long)

    private val events: MutableList<Event> = loadEvents()
    private val searches: MutableList<Search> = loadSearches()

    // ------------------------------------------------------------------ learning

    fun onSearch(query: String) {
        val q = query.trim()
        if (q.length < 2) return
        synchronized(lock) {
            searches.add(Search(q, System.currentTimeMillis()))
            while (searches.size > MAX_SEARCHES) searches.removeAt(0)
            save()
        }
    }

    /** Call when a song stops (ended, skipped, or user changed song). playedMs = how long it actually played. */
    fun onPlayed(
        song: SmartSong,
        playedMs: Long,
        liked: Boolean = false,
    ) {
        val completion =
            if (song.durationMs > 0) {
                (playedMs.toFloat() / song.durationMs.toFloat()).coerceIn(0f, 1f)
            } else {
                if (playedMs >= 60_000L) 1f else 0f
            }
        // Under 8s is almost always an accidental tap, do not learn from it as a skip signal.
        if (playedMs < 8_000L && !liked) return
        synchronized(lock) {
            events.add(Event(song.id, song.title, cleanArtist(song.artist), System.currentTimeMillis(), completion, liked))
            while (events.size > MAX_EVENTS) events.removeAt(0)
            save()
        }
    }

    fun onLiked(song: SmartSong) {
        synchronized(lock) {
            events.add(Event(song.id, song.title, cleanArtist(song.artist), System.currentTimeMillis(), 1f, true))
            while (events.size > MAX_EVENTS) events.removeAt(0)
            save()
        }
    }

    fun clear() {
        synchronized(lock) {
            events.clear()
            searches.clear()
            save()
        }
    }

    // ------------------------------------------------------------------ picking

    /**
     * Best next song for [current] from [candidates] (usually the related / radio list).
     * [queueIds] = ids already in the queue, so they are not picked again.
     * Returns null only if there are no usable candidates.
     */
    fun pickNext(
        current: SmartSong?,
        candidates: List<SmartSong>,
        queueIds: Set<String> = emptySet(),
    ): SmartNextResult? {
        val ranked = rank(current, candidates, queueIds)
        if (ranked.isEmpty()) return null
        // Take the best few and sample by score: always on-vibe, but not the same song every time.
        val top = ranked.take(TOP_K)
        val best = top.first().second
        val weights = top.map { exp(((it.second - best) / TEMPERATURE).toDouble()) }
        val total = weights.sum()
        var r = random.nextDouble() * total
        for (i in top.indices) {
            r -= weights[i]
            if (r <= 0) return SmartNextResult(top[i].first, top[i].second)
        }
        return SmartNextResult(top.first().first, best)
    }

    /** Candidates sorted best -> worst with their score. Bad matches (very low score) are dropped. */
    fun rank(
        current: SmartSong?,
        candidates: List<SmartSong>,
        queueIds: Set<String> = emptySet(),
    ): List<Pair<SmartSong, Float>> {
        val snapshot = synchronized(lock) { buildSnapshot() }
        val seen = HashSet<String>()
        val out = ArrayList<Pair<SmartSong, Float>>()
        for (c in candidates) {
            if (c.id.isBlank() || !seen.add(c.id)) continue
            if (c.id == current?.id) continue
            val s = score(c, current, queueIds, snapshot)
            if (s > MIN_SCORE) out.add(c to s)
        }
        out.sortByDescending { it.second }
        // If the filter was too strict (cold start / weird data) fall back to everything, best first.
        if (out.isEmpty()) {
            for (c in candidates) {
                if (c.id.isBlank() || c.id == current?.id || c.id in queueIds) continue
                out.add(c to score(c, current, queueIds, snapshot))
            }
            out.sortByDescending { it.second }
        }
        return out
    }

    /**
     * Smart shuffle: NOT random. Builds a playlist order where each next song fits the previous one,
     * favourite artists come earlier, and the same artist is never back-to-back.
     */
    fun smartShuffle(
        songs: List<SmartSong>,
        current: SmartSong? = null,
    ): List<SmartSong> {
        if (songs.size <= 1) return songs
        val snapshot = synchronized(lock) { buildSnapshot() }
        val remaining = songs.filter { it.id != current?.id }.distinctBy { it.id }.toMutableList()
        val result = ArrayList<SmartSong>(remaining.size)
        var prev: SmartSong? = current
        val recentArtists = ArrayDeque<String>()
        current?.let { recentArtists.addLast(cleanArtist(it.artist)) }

        while (remaining.isNotEmpty()) {
            var bestIdx = 0
            var bestScore = -Float.MAX_VALUE
            for (i in remaining.indices) {
                val c = remaining[i]
                var s = score(c, prev, emptySet(), snapshot)
                // spread artists out
                val a = cleanArtist(c.artist)
                if (recentArtists.contains(a)) s -= 2.5f
                // tiny jitter so two shuffles are not identical
                s += random.nextFloat() * 0.6f
                if (s > bestScore) {
                    bestScore = s
                    bestIdx = i
                }
            }
            val picked = remaining.removeAt(bestIdx)
            result.add(picked)
            prev = picked
            recentArtists.addLast(cleanArtist(picked.artist))
            if (recentArtists.size > 3) recentArtists.removeFirst()
        }
        return result
    }

    // ------------------------------------------------------------------ scoring

    private class Snapshot(
        val now: Long,
        val artistScore: Map<String, Float>,
        val tokenScore: Map<String, Float>,
        val recentIds: List<String>, // newest last
        val skippedIds: Set<String>,
        val lastArtists: List<String>, // newest last
        val searchTokens: Map<String, Float>,
    )

    private fun buildSnapshot(): Snapshot {
        val now = System.currentTimeMillis()
        val artist = HashMap<String, Float>()
        val token = HashMap<String, Float>()
        val skipped = HashSet<String>()

        for (e in events) {
            val rec = recency(now - e.time)
            val signal =
                when {
                    e.liked -> 1.6f
                    e.completion >= 0.8f -> 1.0f
                    e.completion >= SKIP_COMPLETION -> 0.35f
                    else -> -1.0f
                }
            val v = signal * rec
            artist[e.artist] = (artist[e.artist] ?: 0f) + v
            for (t in tokens(e.title)) token[t] = (token[t] ?: 0f) + v * 0.6f
            for (t in tokens(e.artist)) token[t] = (token[t] ?: 0f) + v * 0.4f
            if (e.skipped && now - e.time < 3 * DAY_MS) skipped.add(e.id)
        }

        val st = HashMap<String, Float>()
        for (s in searches) {
            val rec = recency(now - s.time)
            for (t in tokens(s.query)) st[t] = (st[t] ?: 0f) + rec
        }

        return Snapshot(
            now = now,
            artistScore = artist,
            tokenScore = token,
            recentIds = events.takeLast(RECENT_WINDOW).map { it.id },
            skippedIds = skipped,
            lastArtists = events.takeLast(3).map { it.artist },
            searchTokens = st,
        )
    }

    private fun score(
        c: SmartSong,
        seed: SmartSong?,
        queueIds: Set<String>,
        snap: Snapshot,
    ): Float {
        var s = 0f
        val cArtist = cleanArtist(c.artist)
        val cTokens = tokens(c.title) + tokens(c.artist)
        val title = c.title.lowercase()

        // 1) taste: artists the user keeps finishing / liking (negative if they keep skipping)
        s += 2.0f * tanh((snap.artistScore[cArtist] ?: 0f) / 2f)

        // 2) taste: words in titles the user likes
        if (cTokens.isNotEmpty()) {
            val avg = cTokens.sumOf { (snap.tokenScore[it] ?: 0f).toDouble() }.toFloat() / cTokens.size
            s += 1.0f * tanh(avg)
        }

        // 3) vibe with the current song
        if (seed != null) {
            val sTokens = tokens(seed.title) + tokens(seed.artist)
            s += 1.6f * jaccard(cTokens, sTokens)

            val sArtist = cleanArtist(seed.artist)
            if (cArtist == sArtist) {
                s += 1.0f
                // but do not loop the same artist forever
                val sameInRow = snap.lastArtists.takeLast(2).count { it == cArtist }
                if (sameInRow >= 2) s -= 1.8f
            }

            if (scriptOf(c.title) == scriptOf(seed.title)) s += 0.9f else s -= 0.6f

            if (seed.durationMs > 0 && c.durationMs > 0) {
                val ratio = c.durationMs.toFloat() / seed.durationMs.toFloat()
                if (ratio in 0.6f..1.5f) s += 0.3f
            }
        }

        // 4) what the user searched recently
        if (snap.searchTokens.isNotEmpty() && cTokens.isNotEmpty()) {
            val m = cTokens.sumOf { (snap.searchTokens[it] ?: 0f).toDouble() }.toFloat()
            s += 0.8f * tanh(m)
        }

        // 5) do not repeat
        if (c.id in queueIds) s -= 6f
        val recentIdx = snap.recentIds.lastIndexOf(c.id)
        if (recentIdx >= 0) {
            // more recent = bigger penalty
            val age = snap.recentIds.size - recentIdx
            s -= 1.0f + 3.0f * (1f - age.toFloat() / RECENT_WINDOW.toFloat())
        }
        if (c.id in snap.skippedIds) s -= 4f

        // 6) junk / non-song content
        if (JUNK.any { title.contains(it) }) s -= 3f
        if (c.durationMs > 0) {
            if (c.durationMs < 60_000L) s -= 2.5f // shorts / snippets
            if (c.durationMs > 9 * 60_000L) s -= 2.0f // long mixes
        }

        return s
    }

    // ------------------------------------------------------------------ helpers

    private fun recency(ageMs: Long): Float {
        val hours = max(0L, ageMs) / 3_600_000f
        return exp(-hours / 96f) // about 4 day memory, recent matters most
    }

    private fun jaccard(
        a: Set<String>,
        b: Set<String>,
    ): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        val inter = a.count { it in b }
        val union = a.size + b.size - inter
        return if (union == 0) 0f else inter.toFloat() / union.toFloat()
    }

    private fun tokens(text: String): Set<String> {
        val out = HashSet<String>()
        val sb = StringBuilder()
        fun flush() {
            if (sb.length >= 2) {
                val w = sb.toString()
                if (w !in STOP) out.add(w)
            }
            sb.setLength(0)
        }
        for (ch in text.lowercase()) {
            if (ch.isLetterOrDigit()) sb.append(ch) else flush()
        }
        flush()
        return out
    }

    /** "Arijit Singh, Shreya Ghoshal" -> "arijit singh" (first artist, normalised). */
    private fun cleanArtist(artist: String): String {
        val first = artist.split(',', '&', '/', ';').firstOrNull() ?: artist
        return first
            .lowercase()
            .replace(" - topic", "")
            .replace("vevo", "")
            .trim()
    }

    /** Dominant writing script of a title: 0 latin, 1 devanagari, 2 bengali, 3 other. */
    private fun scriptOf(text: String): Int {
        var latin = 0
        var deva = 0
        var beng = 0
        var other = 0
        for (ch in text) {
            if (!ch.isLetter()) continue
            when (ch.code) {
                in 0x0900..0x097F -> deva++
                in 0x0980..0x09FF -> beng++
                in 0x0041..0x024F -> latin++
                else -> other++
            }
        }
        val m = max(max(latin, deva), max(beng, other))
        if (m == 0) return 0
        return when (m) {
            latin -> 0
            deva -> 1
            beng -> 2
            else -> 3
        }
    }

    // ------------------------------------------------------------------ storage

    private fun save() {
        val ev = JSONArray()
        for (e in events) {
            ev.put(
                JSONObject()
                    .put("i", e.id)
                    .put("t", e.title)
                    .put("a", e.artist)
                    .put("ts", e.time)
                    .put("c", e.completion.toDouble())
                    .put("l", e.liked),
            )
        }
        val se = JSONArray()
        for (s in searches) se.put(JSONObject().put("q", s.query).put("ts", s.time))
        prefs.edit().putString("events", ev.toString()).putString("searches", se.toString()).apply()
    }

    private fun loadEvents(): MutableList<Event> {
        val out = ArrayList<Event>()
        try {
            val arr = JSONArray(prefs.getString("events", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    Event(
                        id = o.getString("i"),
                        title = o.optString("t"),
                        artist = o.optString("a"),
                        time = o.optLong("ts"),
                        completion = o.optDouble("c", 0.0).toFloat(),
                        liked = o.optBoolean("l"),
                    ),
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun loadSearches(): MutableList<Search> {
        val out = ArrayList<Search>()
        try {
            val arr = JSONArray(prefs.getString("searches", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Search(o.getString("q"), o.optLong("ts")))
            }
        } catch (_: Exception) {
        }
        return out
    }

    companion object {
        private const val MAX_EVENTS = 300
        private const val MAX_SEARCHES = 60
        private const val RECENT_WINDOW = 40
        private const val SKIP_COMPLETION = 0.25f
        private const val TOP_K = 4
        private const val TEMPERATURE = 0.7f
        private const val MIN_SCORE = -2.5f
        private const val DAY_MS = 24L * 3_600_000L

        private val STOP =
            setOf(
                "official", "video", "audio", "lyric", "lyrics", "lyrical", "full", "hd", "4k", "feat", "ft",
                "from", "movie", "film", "song", "songs", "new", "latest", "the", "and", "with", "by", "music",
                "topic", "version", "out", "now", "ost",
            )

        private val JUNK =
            listOf(
                "reaction", "tutorial", "interview", "podcast", "trailer", "teaser", "shorts",
                "status video", "behind the scenes", "making of", "how to", "karaoke", "8d audio", "slowed + reverb",
            )
    }
}

/** Result of [SmartNextPicker.pickNext]. */
data class SmartNextResult(
    val song: SmartSong,
    val score: Float,
)
