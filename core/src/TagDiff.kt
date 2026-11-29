package com.yyoo.ototag.core

/**
 * Human-readable "what will change" data for the pre-apply preview:
 * one entry per field whose value differs between the file's current
 * tag and the candidate about to be written. The preview lets the
 * user pick, per field, whether the new value goes in.
 */
object TagDiff {
    data class Change(val key: String, val before: String, val after: String)

    fun changes(old: TagData, new: TagData): List<Change> {
        val out = ArrayList<Change>()
        fun f(key: String, o: String, n: String) {
            if (o != n) out.add(Change(key, o, n))
        }
        f("title", old.title, new.title)
        f("artist", old.artist, new.artist)
        f("album", old.album, new.album)
        f("album_artist", old.albumArtist, new.albumArtist)
        f("year", old.year, new.year)
        fun num(v: String, tot: String) =
            if (tot.isBlank()) v else "$v/$tot"
        if (old.track != new.track || old.trackTotal != new.trackTotal)
            out.add(Change("track", num(old.track, old.trackTotal),
                num(new.track, new.trackTotal)))
        if (old.disc != new.disc || old.discTotal != new.discTotal)
            out.add(Change("disc", num(old.disc, old.discTotal),
                num(new.disc, new.discTotal)))
        f("genre", old.genre, new.genre)
        f("composer", old.composer, new.composer)
        f("comment", old.comment, new.comment)
        f("isrc", old.isrc, new.isrc)
        val coverChanges = when {
            new.cover != null && old.cover == null -> true
            new.cover != null && old.cover != null -> !old.cover.contentEquals(new.cover)
            else -> false
        }
        if (coverChanges) out.add(Change("cover", "", ""))
        if (new.lyrics.isNotBlank() && new.lyrics != old.lyrics)
            out.add(Change("lyrics", "", ""))
        return out
    }

    /**
     * The tag to write when only [picked] of the [changes] are taken
     * from [new]: an offered-but-unpicked field keeps its [old] value.
     * Fields that were not offered (including a cleared lyrics field
     * or a removed cover, which are never offered) keep [new]'s value.
     * Starts from [new] so non-displayed data (MusicBrainz IDs) still
     * comes along.
     */
    fun applyChanges(old: TagData, new: TagData, changes: List<Change>,
                     picked: Set<String>): TagData {
        val offered = changes.map { it.key }.toSet()
        fun unpicked(key: String) = key in offered && key !in picked
        val r = new.copy()
        if (unpicked("title")) r.title = old.title
        if (unpicked("artist")) r.artist = old.artist
        if (unpicked("album")) r.album = old.album
        if (unpicked("album_artist")) r.albumArtist = old.albumArtist
        if (unpicked("year")) r.year = old.year
        if (unpicked("track")) { r.track = old.track; r.trackTotal = old.trackTotal }
        if (unpicked("disc")) { r.disc = old.disc; r.discTotal = old.discTotal }
        if (unpicked("genre")) r.genre = old.genre
        if (unpicked("composer")) r.composer = old.composer
        if (unpicked("comment")) r.comment = old.comment
        if (unpicked("isrc")) r.isrc = old.isrc
        if (unpicked("lyrics")) r.lyrics = old.lyrics
        if (unpicked("cover")) {
            r.cover = old.cover; r.coverW = old.coverW; r.coverH = old.coverH
        }
        return r
    }

    /** Display lines: field name, then Before/After on separate lines. */
    fun lines(old: TagData, new: TagData): List<String> {
        val out = ArrayList<String>()
        for (c in changes(old, new)) {
            if (c.key == "cover" || c.key == "lyrics") {
                out.add("${Strings.t(c.key)}: ${Strings.t("changed")}")
                continue
            }
            out.add(Strings.t(c.key))
            out.add("  ${Strings.t("before")}: ${c.before.ifBlank { "—" }}")
            out.add("  ${Strings.t("after")}: ${c.after.ifBlank { "—" }}")
        }
        return out
    }
}
