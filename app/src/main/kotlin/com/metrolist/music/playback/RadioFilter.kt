/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import com.metrolist.innertube.models.SongItem

/**
 * Pure filter for "same vibe" radio recommendations (no Android dependencies, unit-testable).
 *
 * Drops: ids in [excludeIds] (already played this session / already queued), duplicates,
 * podcast episodes, and anything longer than [MAX_DURATION_SEC].
 */
object RadioFilter {
    /** Songs longer than this (8 min) are skipped. */
    const val MAX_DURATION_SEC = 480

    /** Keep at least this many songs ahead of the current index. */
    const val MIN_AHEAD = 10

    private const val TYPE_PODCAST_EPISODE = "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"

    /** "Hide devotional songs" setting (kept in sync by MusicService). Only affects recommendations / radio. */
    @Volatile
    var hideDevotional: Boolean = true

    private val DEVOTIONAL_LATIN = Regex(
        "(?<![a-z])(?:bhajan|bhakti|bhakthi|aarti|aarthi|chalisa|mantra|stotram|stotra|kirtan|devotional|" +
            "jagrata|jagran|jagrata|mata rani|jai mata|maa durga|ma durga|durga maa|durga puja|sherawali|maiya|" +
            "shyama sangeet|shyama sangit|jai shri|jai shree|namah shivaya|hanuman|gayatri|bhakti geet|bhajans)s?(?![a-z])",
    )
    private val DEVOTIONAL_NATIVE = listOf(
        "भजन", "भक्ति", "आरती", "चालीसा", "मंत्र", "जागरण", "कीर्तन", "माता रानी", "जय माता", "मां दुर्गा",
        "ভজন", "ভক্তি", "আরতি", "শ্যামা সংগীত", "শ্যামাসংগীত", "মা দুর্গা", "কীর্তন", "মন্ত্র",
    )

    /** Karaoke tracks, 8D / bass-boosted re-uploads, jukeboxes, trailers, interviews... are never worth a feed slot. */
    private val JUNK = Regex(
        "(?<![a-z0-9])(?:karaoke|8d audio|8d song|8d music|8d version|bass boosted|nightcore|jukebox|full album|" +
            "tutorial|reaction|trailer|teaser|ringtone|whatsapp status|status video|making of|behind the scenes|interview)(?![a-z0-9])",
    )

    fun isJunk(title: String): Boolean = JUNK.containsMatchIn(title.lowercase())

    /** Remixes live in their own category (Home > Remix); they never come up in the feed or in radio. */
    private val REMIX = Regex(
        "(?<![a-z0-9])(?:remix(?:ed)?|rmx|bootleg|mashup|(?:club|dance|extended|dub|vip|dj|party|festival) mix)(?![a-z0-9])",
    )

    fun isRemix(title: String): Boolean = REMIX.containsMatchIn(title.lowercase())

    /** Bhakti / bhajan / aarti / mantra / Mata-Maa devotional titles (Latin, Devanagari and Bengali script). */
    fun isDevotional(title: String, artists: List<String> = emptyList()): Boolean {
        val text = (title + " " + artists.joinToString(" ")).lowercase()
        return DEVOTIONAL_LATIN.containsMatchIn(text) || DEVOTIONAL_NATIVE.any { text.contains(it) }
    }

    fun isMusicCandidate(
        item: SongItem,
        maxDurationSec: Int = MAX_DURATION_SEC,
    ): Boolean {
        if (item.isEpisode) return false
        if (item.musicVideoType == TYPE_PODCAST_EPISODE) return false
        if (hideDevotional && isDevotional(item.title, item.artists.map { it.name })) return false
        if (isJunk(item.title)) return false
        if (isRemix(item.title)) return false
        val duration = item.duration
        if (duration != null && duration > maxDurationSec) return false
        return true
    }

    /**
     * @param keepId an id that is never dropped by [excludeIds] / duration rules (the seed song of
     * the radio, so the queue index stays valid). It is still de-duplicated.
     */
    fun filter(
        items: List<SongItem>,
        excludeIds: Set<String> = emptySet(),
        keepId: String? = null,
        maxDurationSec: Int = MAX_DURATION_SEC,
    ): List<SongItem> {
        val seen = HashSet<String>()
        val out = ArrayList<SongItem>(items.size)
        for (item in items) {
            if (!seen.add(item.id)) continue
            val isKeep = keepId != null && item.id == keepId
            if (!isKeep) {
                if (item.id in excludeIds) continue
                if (!isMusicCandidate(item, maxDurationSec)) continue
            }
            out += item
        }
        return out
    }

    /** True when fewer than [MIN_AHEAD] songs remain after [currentIndex]. */
    fun needsMore(
        mediaItemCount: Int,
        currentIndex: Int,
        minAhead: Int = MIN_AHEAD,
    ): Boolean = mediaItemCount - currentIndex - 1 < minAhead
}
