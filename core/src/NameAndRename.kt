package com.yyoo.ototag.core

import java.io.File

data class ParsedName(
    var trackNo: String = "",
    var artist: String = "",
    var title: String = "",
    var albumHint: String = "",
    var artistHint: String = ""
)

object NameParser {
    private val noise = listOf(
        Regex("""\[(?i:320kbps|256kbps|128kbps|flac|mp3|hq|hd|mv|pv)\]"""),
        Regex("""(?i)www\.[^\s]+"""),
        Regex("""(?i)\bdownload\b""")
    )

    fun parse(file: File): ParsedName {
        var base = file.nameWithoutExtension
        val p = ParsedName()
        p.albumHint = file.parentFile?.name ?: ""
        p.artistHint = file.parentFile?.parentFile?.name ?: ""
        for (n in noise) base = base.replace(n, " ")
        base = base.replace('_', ' ').replace(Regex("""\s+"""), " ").trim()
        // leading track number: "01. ", "01 - ", "01 "
        val m = Regex("""^(\d{1,3})[\s\.\-]+(.*)$""").find(base)
        if (m != null) { p.trackNo = m.groupValues[1]; base = m.groupValues[2].trim() }
        // feat. stays in the title; brackets with extra info are split off but kept searchable via title
        val bracket = Regex("""^(.*?)\s*[\(\[]([^\)\]]+)[\)\]](.*)$""").find(base)
        if (bracket != null && !bracket.groupValues[2].startsWith("feat", true) &&
            !bracket.groupValues[2].startsWith("ft", true)) {
            base = (bracket.groupValues[1] + " " + bracket.groupValues[3]).trim()
        }
        val sep = " - "
        if (base.contains(sep)) {
            val a = base.substringBefore(sep).trim()
            val b = base.substringAfter(sep).trim()
            // default: artist - title. The caller also tries the swap.
            p.artist = a; p.title = b
        } else {
            p.title = base
        }
        if (p.artist.isBlank() && p.artistHint.isNotBlank() && p.artistHint != p.albumHint) {
            // folder layout "Artist/Album/file" - only a hint, do not overwrite a parsed artist
        }
        return p
    }

    /** Query variants: parsed, swapped artist/title, title-only + folder hints. */
    fun queries(p: ParsedName): List<Triple<String, String, String>> {
        val out = ArrayList<Triple<String, String, String>>()
        out.add(Triple(p.title, p.artist, ""))
        if (p.artist.isNotBlank() && p.title.isNotBlank())
            out.add(Triple(p.artist, p.title, "")) // swapped interpretation: (title, artist)
        if (p.albumHint.isNotBlank())
            out.add(Triple(p.title, p.artist, p.albumHint))
        return out.distinct()
    }
}

object Renamer {
    private val bad = Regex("""[\\/:*?"<>|\u0000-\u001F]""")

    fun sanitize(name: String): String {
        var s = name.replace(bad, " ")
        s = s.replace(Regex("""\s+"""), " ").trim().trimEnd('.', ' ')
        if (s.length > 120) s = s.substring(0, 120).trim()
        return s
    }

    fun applyPattern(pattern: String, d: TagData, fallbackTitle: String): String {
        var s = pattern
        s = s.replace("%track%", d.track.padStart(2, '0').ifBlank { "00" })
        s = s.replace("%disc%", d.disc.ifBlank { "1" })
        s = s.replace("%title%", d.title.ifBlank { fallbackTitle })
        s = s.replace("%artist%", d.artist)
        s = s.replace("%album%", d.album)
        s = s.replace("%year%", d.year)
        return sanitize(s)
    }

    private val trackPrefix =
        Regex("^\\d{1,3}(?:\\s*[.\\-_)\\]、。，．~:：]\\s*|\\s+)")

    /**
     * Removes a leading track-number prefix from a base file name:
     * "01. Lemon" -> "Lemon", "02 アイドル" -> "アイドル",
     * "01-02 Duet" -> "Duet" (two passes, for disc-track prefixes).
     * A leading number only goes when a separator or whitespace
     * follows it, so "24K Magic" and "2024 Song" stay untouched,
     * and a name that is only a number is returned as it is.
     */
    fun stripTrackPrefix(base: String): String {
        var s = base.trim()
        repeat(2) {
            val m = trackPrefix.find(s) ?: return s
            val rest = s.substring(m.value.length).trim()
            if (rest.isEmpty()) return s
            s = rest
        }
        return s
    }

    /**
     * Substitution values taken from the file name itself. Renaming only
     * ever renames the file, so the pattern works on what the name already
     * says (its own track number, title, artist) — never on tag contents.
     */
    fun dataFromName(p: ParsedName): TagData = TagData(
        title = p.title, artist = p.artist, album = p.albumHint, track = p.trackNo
    )

    /** "01. Title" style base name built from applied tags; "" when there is no title. */
    fun nameFromTag(d: TagData): String = nameFromFields(d, listOf("track", "title"))

    /** The tag fields a file name can be built from, in name order. */
    val NAME_FIELDS = listOf("track", "title", "artist", "album")

    /**
     * Builds a base file name from the chosen tag fields: the track
     * becomes a "01. " prefix, the remaining fields join with " - ".
     * Blank fields are skipped; "" when nothing usable remains.
     */
    fun nameFromFields(d: TagData, fields: List<String>): String {
        var prefix = ""
        if ("track" in fields) {
            val n = d.track.substringBefore('/').trim().toIntOrNull()
            if (n != null) prefix = "%02d. ".format(n)
        }
        val parts = ArrayList<String>()
        if ("title" in fields && d.title.isNotBlank()) parts.add(d.title.trim())
        if ("artist" in fields && d.artist.isNotBlank()) parts.add(d.artist.trim())
        if ("album" in fields && d.album.isNotBlank()) parts.add(d.album.trim())
        if (parts.isEmpty()) return ""
        return sanitize(prefix + parts.joinToString(" - "))
    }

    /** Returns the new File, or null on collision/failure. Extension never changes. */
    fun rename(file: File, newBase: String): File? {
        val clean = sanitize(newBase)
        if (clean.isBlank()) return null
        val target = File(file.parentFile, clean + "." + file.extension)
        if (target.exists() && target.absolutePath != file.absolutePath) return null
        if (target.absolutePath == file.absolutePath) return file
        return if (file.renameTo(target)) target else null
    }
}
