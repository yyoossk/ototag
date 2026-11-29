package com.yyoo.ototag

import android.app.Activity
import android.app.AlertDialog
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.yyoo.ototag.core.AnimeThemesClient
import com.yyoo.ototag.core.AtSong
import com.yyoo.ototag.core.AudiusClient
import com.yyoo.ototag.core.AudiusTrack
import com.yyoo.ototag.core.DeezerClient
import com.yyoo.ototag.core.DeezerTrack
import com.yyoo.ototag.core.ItunesClient
import com.yyoo.ototag.core.ItunesTrack
import com.yyoo.ototag.core.VgmdbClient
import com.yyoo.ototag.core.VgmdbTrack
import com.yyoo.ototag.core.MbCandidate
import com.yyoo.ototag.core.MbClient
import com.yyoo.ototag.core.NameParser
import com.yyoo.ototag.core.NdlClient
import com.yyoo.ototag.core.NdlRecord
import com.yyoo.ototag.core.ParsedName
import com.yyoo.ototag.core.Strings
import com.yyoo.ototag.core.TagData
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

object SearchFlow {

    // Only the newest search may touch the screen. A search that has
    // been superseded (its file was skipped, the next file is already
    // searching) must not open a chooser, append candidates into the
    // new search's chooser, or fire its callbacks.
    private val genCounter = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var activeChooser: AlertDialog? = null

    /**
     * Searches off the UI thread while a progress dialog stays on screen the
     * whole time, until the candidate list replaces it. In a bulk run the
     * caller passes a progressLabel ("2 / 5\nfilename"), onSkip moves to the
     * next file from the chooser, and onStop aborts the run from the
     * progress dialog.
     */
    fun start(
        activity: Activity,
        tag: TagData?,
        parsed: ParsedName?,
        localFile: java.io.File? = null,
        progressLabel: String? = null,
        onSkip: (() -> Unit)? = null,
        onStop: (() -> Unit)? = null,
        bulk: Boolean = false,
        onPicked: (TagData) -> Unit
    ) {
        // The user can type / edit the search words before the search runs.
        val autoQuery = com.yyoo.ototag.core.SearchText.normalizeQuery(listOfNotNull(
            tag?.title?.takeIf { it.isNotBlank() } ?: parsed?.title,
            tag?.artist?.takeIf { it.isNotBlank() } ?: parsed?.artist
        ).joinToString(" "))
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val input = android.widget.EditText(activity).apply {
            setText(autoQuery)
            setSelection(autoQuery.length)
            hint = Strings.t("enter_query")
            setSingleLine(true)
        }
        // Detailed search: title and artist as separate fields (MusicBrainz
        // gets a fielded query; the other sources get the combined words).
        val detailTitle = android.widget.EditText(activity).apply {
            hint = Strings.t("title"); setSingleLine(true)
            visibility = android.view.View.GONE
        }
        val detailArtist = android.widget.EditText(activity).apply {
            hint = Strings.t("artist"); setSingleLine(true)
            visibility = android.view.View.GONE
        }
        val detailBox = android.widget.CheckBox(activity).apply {
            text = Strings.t("detailed_search")
            setOnCheckedChangeListener { _, on ->
                val v = if (on) android.view.View.VISIBLE else android.view.View.GONE
                detailTitle.visibility = v; detailArtist.visibility = v
            }
        }
        val wrap = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(input); addView(detailBox); addView(detailTitle); addView(detailArtist)
        }
        AlertDialog.Builder(activity)
            .setTitle(Strings.t("enter_query"))
            .setView(wrap)
            .setPositiveButton(Strings.t("search")) { _, _ ->
                if (detailBox.isChecked) {
                    val dt = com.yyoo.ototag.core.SearchText.normalizeQuery(detailTitle.text.toString())
                    val da = com.yyoo.ototag.core.SearchText.normalizeQuery(detailArtist.text.toString())
                    if (dt.isBlank() && da.isBlank()) { onStop?.invoke() }
                    else runSearch(activity, tag, parsed, localFile,
                        listOf(dt, da).filter { it.isNotBlank() }.joinToString(" "),
                        false, progressLabel, onSkip, onStop, bulk, onPicked,
                        detail = dt to da)
                } else {
                    // Width/case differences in the typed words are folded
                    // away, so 「Ｌｅｍｏｎ」 and "lemon" search the same.
                    val q = com.yyoo.ototag.core.SearchText.normalizeQuery(input.text.toString())
                    if (q.isBlank()) { onStop?.invoke() }
                    else runSearch(activity, tag, parsed, localFile, q, q == autoQuery,
                        progressLabel, onSkip, onStop, bulk, onPicked)
                }
            }
            .setNegativeButton(Strings.t("cancel")) { _, _ -> onStop?.invoke() }
            .show()
    }

    private fun runSearch(
        activity: Activity,
        tag: TagData?,
        parsed: ParsedName?,
        localFile: java.io.File?,
        query: String,
        auto: Boolean,
        progressLabel: String?,
        onSkip: (() -> Unit)?,
        onStop: (() -> Unit)?,
        bulk: Boolean,
        onPicked: (TagData) -> Unit,
        detail: Pair<String, String>? = null
    ) {
        val trackKey = localFile?.name
            ?: ((tag?.title ?: parsed?.title ?: "") + "|" + (tag?.artist ?: parsed?.artist ?: ""))
        val myGen = genCounter.incrementAndGet()
        activeChooser?.let { if (it.isShowing) it.dismiss() }
        val stopped = AtomicBoolean(false)
        val progress = showProgress(activity, Strings.t("searching"), progressLabel) {
            stopped.set(true)
            onStop?.invoke()
        }
        thread {
            val found = LinkedHashMap<String, MbCandidate>()
            val fpCands = java.util.Collections.synchronizedList(ArrayList<MbCandidate>())
            var mbError: Exception? = null
            var atSongs: List<AtSong> = emptyList()
            var itunes: List<ItunesTrack> = emptyList()
            var deezer: List<DeezerTrack> = emptyList()
            var vgmdb: List<VgmdbTrack> = emptyList()
            var audius: List<AudiusTrack> = emptyList()
            var ndl: List<NdlRecord> = emptyList()
            // All enabled sources are queried in parallel; the results are
            // still presented in the fixed source order afterwards.
            val jobs = ArrayList<Thread>()
            if (com.yyoo.ototag.core.SearchSources.mb) jobs.add(thread {
                try {
                    if (detail != null) {
                        for (c in MbClient.searchByTagsOrName(detail.first, detail.second, ""))
                            synchronized(found) { found.putIfAbsent(c.recordingId, c) }
                    } else if (!auto) {
                        for (c in MbClient.searchFreeText(query))
                            synchronized(found) { found.putIfAbsent(c.recordingId, c) }
                    } else {
                        if (tag != null && !tag.isBasicallyEmpty()) {
                            for (c in MbClient.searchByTagsOrName(tag.title, tag.artist, tag.album))
                                synchronized(found) { found.putIfAbsent(c.recordingId, c) }
                        }
                        if (found.isEmpty() && parsed != null) {
                            for ((t, a, al) in NameParser.queries(parsed)) {
                                for (c in MbClient.searchByTagsOrName(t, a, al))
                                    synchronized(found) { found.putIfAbsent(c.recordingId, c) }
                                if (found.isNotEmpty()) break
                            }
                        }
                    }
                } catch (e: Exception) { mbError = e }
            })
            if (com.yyoo.ototag.core.SearchSources.animeThemes) jobs.add(thread {
                atSongs = try {
                    if (!auto) AnimeThemesClient.searchSongs(query)
                    else {
                        val q1 = tag?.title?.takeIf { it.isNotBlank() } ?: parsed?.title ?: ""
                        val q2 = tag?.artist?.takeIf { it.isNotBlank() } ?: parsed?.artist ?: ""
                        val first = if (q1.isNotBlank()) AnimeThemesClient.searchSongs(q1) else emptyList()
                        if (first.isNotEmpty() || q2.isBlank() || q2 == q1) first
                        else AnimeThemesClient.searchSongs(q2)
                    }
                } catch (e: Exception) { emptyList() }
            })
            if (com.yyoo.ototag.core.SearchSources.itunes) jobs.add(thread {
                itunes = try {
                    if (!auto) ItunesClient.search(query)
                    else {
                        val q1 = listOfNotNull(
                            tag?.title?.takeIf { it.isNotBlank() },
                            tag?.artist?.takeIf { it.isNotBlank() }).joinToString(" ")
                        val q2 = listOfNotNull(parsed?.title, parsed?.artist).joinToString(" ")
                        val first = if (q1.isNotBlank()) ItunesClient.search(q1) else emptyList()
                        if (first.isNotEmpty() || q2.isBlank() || q2 == q1) first
                        else ItunesClient.search(q2)
                    }
                } catch (e: Exception) { emptyList() }
            })
            if (com.yyoo.ototag.core.SearchSources.deezer) jobs.add(thread {
                deezer = try {
                    if (!auto) DeezerClient.search(query)
                    else {
                        val q1 = listOfNotNull(
                            tag?.title?.takeIf { it.isNotBlank() },
                            tag?.artist?.takeIf { it.isNotBlank() }).joinToString(" ")
                        val q2 = listOfNotNull(parsed?.title, parsed?.artist).joinToString(" ")
                        val first = if (q1.isNotBlank()) DeezerClient.search(q1) else emptyList()
                        if (first.isNotEmpty() || q2.isBlank() || q2 == q1) first
                        else DeezerClient.search(q2)
                    }
                } catch (e: Exception) { emptyList() }
            })
            if (com.yyoo.ototag.core.SearchSources.vgmdb) jobs.add(thread {
                vgmdb = try {
                    if (!auto) VgmdbClient.search(query)
                    else {
                        val q1 = tag?.title?.takeIf { it.isNotBlank() } ?: parsed?.title ?: ""
                        val q2 = tag?.album?.takeIf { it.isNotBlank() } ?: parsed?.albumHint ?: ""
                        val first = if (q1.isNotBlank()) VgmdbClient.search(q1) else emptyList()
                        if (first.isNotEmpty() || q2.isBlank() || q2 == q1) first
                        else VgmdbClient.search(q2)
                    }
                } catch (e: Exception) { emptyList() }
            })
            if (com.yyoo.ototag.core.SearchSources.audius) jobs.add(thread {
                audius = try {
                    if (!auto) AudiusClient.search(query)
                    else {
                        val q1 = listOf(tag?.title, tag?.artist)
                            .filter { !it.isNullOrBlank() }.joinToString(" ")
                            .ifBlank { parsed?.title ?: "" }
                        val q2 = parsed?.title ?: ""
                        val first = if (q1.isNotBlank()) AudiusClient.search(q1) else emptyList()
                        if (first.isNotEmpty() || q2.isBlank() || q2 == q1) first
                        else AudiusClient.search(q2)
                    }
                } catch (e: Exception) { emptyList() }
            })
            if (com.yyoo.ototag.core.SearchSources.ndl) jobs.add(thread {
                ndl = try {
                    if (!auto) NdlClient.search(query)
                    else {
                        val q1 = tag?.title?.takeIf { it.isNotBlank() } ?: parsed?.title ?: ""
                        val q2 = tag?.album?.takeIf { it.isNotBlank() } ?: parsed?.albumHint ?: ""
                        val first = if (q1.isNotBlank()) NdlClient.search(q1) else emptyList()
                        if (first.isNotEmpty() || q2.isBlank() || q2 == q1) first
                        else NdlClient.search(q2)
                    }
                } catch (e: Exception) { emptyList() }
            })
            // Fingerprint search (AcoustID) runs alongside the text sources
            // when the user has entered their free API key.
            val fpKey = activity.getSharedPreferences("ototag", android.content.Context.MODE_PRIVATE)
                .getString("acoustid_key", "")?.trim() ?: ""
            if (fpKey.isNotBlank() && localFile != null) jobs.add(thread {
                try {
                    val (fp, dur) = Fingerprinter.fingerprint(localFile) ?: return@thread
                    val ids = com.yyoo.ototag.core.AcoustIdClient
                        .lookupRecordingIds(fp, dur, fpKey)
                    for (id in ids.take(5)) {
                        try {
                            MbClient.lookupRecording(id)?.let { fpCands.add(it) }
                        } catch (e: Exception) { }
                    }
                } catch (e: Exception) { }
            })
            // Progressive results: the chooser opens as soon as some
            // source has candidates instead of waiting for the slowest
            // one; sources that finish later append their candidates
            // to the open chooser. (Job keys mirror the creation order.)
            val jobKeys = ArrayList<String>()
            if (com.yyoo.ototag.core.SearchSources.mb) jobKeys.add("mb")
            if (com.yyoo.ototag.core.SearchSources.animeThemes) jobKeys.add("at")
            if (com.yyoo.ototag.core.SearchSources.itunes) jobKeys.add("itunes")
            if (com.yyoo.ototag.core.SearchSources.deezer) jobKeys.add("deezer")
            if (com.yyoo.ototag.core.SearchSources.vgmdb) jobKeys.add("vgmdb")
            if (com.yyoo.ototag.core.SearchSources.audius) jobKeys.add("audius")
            if (com.yyoo.ototag.core.SearchSources.ndl) jobKeys.add("ndl")
            if (fpKey.isNotBlank() && localFile != null) jobKeys.add("fp")
            fun optsFor(key: String): List<Opt> = when (key) {
                "mb" -> buildOpts(mb = synchronized(found) { found.values.toList() })
                "fp" -> buildOpts(fp = synchronized(fpCands) { fpCands.toList() })
                "at" -> buildOpts(at = atSongs)
                "itunes" -> buildOpts(itunes = itunes)
                "deezer" -> buildOpts(deezer = deezer)
                "vgmdb" -> buildOpts(vgmdb = vgmdb)
                "audius" -> buildOpts(audius = audius)
                else -> buildOpts(ndl = ndl)
            }
            val delivered = HashSet<String>()
            var opened = false
            var appendFn: ((List<Opt>) -> Unit)? = null
            var firstAt = 0L
            val pending = ArrayList<Opt>()
            while (true) {
                if (stopped.get()) return@thread
                if (myGen != genCounter.get()) return@thread
                var allDone = delivered.size >= jobs.size
                for (i in jobs.indices) {
                    val key = jobKeys.getOrNull(i) ?: continue
                    if (key in delivered) continue
                    if (jobs[i].isAlive) { allDone = false; continue }
                    delivered.add(key)
                    val opts = optsFor(key)
                    if (opts.isNotEmpty()) {
                        if (firstAt == 0L) firstAt = System.currentTimeMillis()
                        pending.addAll(opts)
                    }
                }
                if (!opened && pending.isNotEmpty() &&
                    (allDone || System.currentTimeMillis() - firstAt >= 1500)) {
                    opened = true
                    val initial = ArrayList(pending); pending.clear()
                    val latch = java.util.concurrent.CountDownLatch(1)
                    activity.runOnUiThread {
                        if (!stopped.get() && myGen == genCounter.get()) {
                            progress.dismiss()
                            appendFn = openChooser(activity, tag, initial, onSkip, bulk, onPicked, trackKey, myGen)
                        }
                        latch.countDown()
                    }
                    latch.await()
                } else if (opened && pending.isNotEmpty()) {
                    val more = ArrayList(pending); pending.clear()
                    activity.runOnUiThread { appendFn?.invoke(more) }
                }
                if (allDone) break
                Thread.sleep(200)
            }
            if (stopped.get()) return@thread
            if (!opened) {
                activity.runOnUiThread {
                    if (stopped.get()) return@runOnUiThread
                    if (myGen != genCounter.get()) return@runOnUiThread
                    progress.dismiss()
                    if (mbError != null) {
                        Ui.failDialog(activity,
                            "${mbError.javaClass.simpleName}: ${mbError.message}")
                        onStop?.invoke()
                    } else if (jobs.isEmpty()) {
                        Toast.makeText(activity, Strings.t("no_results"), Toast.LENGTH_LONG).show()
                        onSkip?.invoke()
                    } else {
                        showRetryDialog(activity, tag, parsed, localFile,
                            progressLabel, onSkip, onStop, bulk, onPicked)
                    }
                }
            } else if (pending.isNotEmpty()) {
                val more = ArrayList(pending)
                activity.runOnUiThread { appendFn?.invoke(more) }
            }
        }
    }

    /**
     * No candidates at all: offer narrower re-searches with just the
     * title or just the artist before giving up on this file.
     */
    private fun showRetryDialog(
        activity: Activity,
        tag: TagData?,
        parsed: ParsedName?,
        localFile: java.io.File?,
        progressLabel: String?,
        onSkip: (() -> Unit)?,
        onStop: (() -> Unit)?,
        bulk: Boolean,
        onPicked: (TagData) -> Unit
    ) {
        val title = tag?.title?.takeIf { it.isNotBlank() } ?: parsed?.title ?: ""
        val artist = tag?.artist?.takeIf { it.isNotBlank() } ?: parsed?.artist ?: ""
        if (title.isBlank() && artist.isBlank()) {
            Toast.makeText(activity, Strings.t("no_results"), Toast.LENGTH_LONG).show()
            onSkip?.invoke()
            return
        }
        val b = AlertDialog.Builder(activity)
            .setTitle(Strings.t("no_results"))
            .setNegativeButton(Strings.t("cancel")) { _, _ -> onSkip?.invoke() }
        if (title.isNotBlank()) b.setPositiveButton(Strings.t("title_only")) { _, _ ->
            runSearch(activity, tag, parsed, localFile, title, false,
                progressLabel, onSkip, onStop, bulk, onPicked)
        }
        if (artist.isNotBlank()) b.setNeutralButton(Strings.t("artist_only")) { _, _ ->
            runSearch(activity, tag, parsed, localFile, artist, false,
                progressLabel, onSkip, onStop, bulk, onPicked)
        }
        b.show()
    }

    /** Indeterminate progress dialog that stays up until dismissed by the flow. */
    private fun showProgress(
        activity: Activity, message: String, label: String?, onCancel: (() -> Unit)?
    ): AlertDialog {
        val pad = (16 * activity.resources.displayMetrics.density).toInt()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
            addView(ProgressBar(activity).apply {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(Ui.VIOLET)
            })
            addView(TextView(activity).apply {
                text = if (label != null) "$message\n$label" else message
                setPadding(pad, 0, 0, 0)
            })
        }
        val builder = AlertDialog.Builder(activity).setView(row)
        if (onCancel != null) {
            builder.setNegativeButton(Strings.t("cancel")) { _, _ -> onCancel() }
        }
        val dlg = builder.create()
        dlg.setCancelable(false)
        dlg.setCanceledOnTouchOutside(false)
        dlg.show()
        return dlg
    }

    /** One candidate row: cover thumbnail, big title, smaller artist/album line. */
    private class Opt(val title: String, var sub: String, val iconUrl: String?,
                      val key: String, val build: () -> TagData)

    // Candidate cover thumbnails: cached for the whole session and decoded
    // at thumbnail size, so reopening a search shows them instantly. The
    // cache is capped (LRU, 120 entries) so a long session cannot grow
    // the app's memory without bound.
    private val iconCache = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, android.graphics.Bitmap>(64, 0.75f, true) {
            override fun removeEldestEntry(
                e: MutableMap.MutableEntry<String, android.graphics.Bitmap>): Boolean = size > 120
        })
    private val iconLoading = java.util.Collections.synchronizedSet(HashSet<String>())
    private val iconWaiters = java.util.Collections.synchronizedMap(
        HashMap<String, MutableList<() -> Unit>>())

    /**
     * Smallest source variant the CDN offers: the row shows ~52dp, so a
     * small, slightly soft image that arrives fast beats a big sharp one.
     */
    private fun thumbUrl(url: String): String = url
        .replace("600x600bb.jpg", "100x100bb.jpg")
        .replace("1000x1000", "150x150")
        .replace("front-250", "front-120")

    /** Folder changed: the session caches tied to the old folder are dropped. */
    fun onFolderChanged() {
        iconCache.clear()
        com.yyoo.ototag.core.SearchCache.clear()
    }

    private val iconGate = java.util.concurrent.Semaphore(6)

    private fun loadIcon(url: String, done: () -> Unit) {
        if (iconCache.containsKey(url)) { done(); return }
        synchronized(iconWaiters) { iconWaiters.getOrPut(url) { mutableListOf() }.add(done) }
        if (!iconLoading.add(url)) return
        thread {
            iconGate.acquire()
            try {
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/120.0 Safari/537.36")
                conn.connectTimeout = 10000
                conn.readTimeout = 15000
                val bytes = conn.inputStream.readBytes()
                val bounds = android.graphics.BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 128 || bounds.outHeight / sample > 128) sample *= 2
                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                if (bmp != null) iconCache[url] = bmp
            } catch (e: Exception) { }
            finally { iconGate.release() }
            iconLoading.remove(url)
            val waiters = synchronized(iconWaiters) { iconWaiters.remove(url) } ?: emptyList()
            for (w in waiters) w()
        }
    }

    /** Builds the chooser rows for whichever sources are passed in. */
    private fun buildOpts(
        mb: List<MbCandidate> = emptyList(),
        fp: List<MbCandidate> = emptyList(),
        at: List<AtSong> = emptyList(),
        itunes: List<ItunesTrack> = emptyList(),
        deezer: List<DeezerTrack> = emptyList(),
        vgmdb: List<VgmdbTrack> = emptyList(),
        audius: List<AudiusTrack> = emptyList(),
        ndl: List<NdlRecord> = emptyList()
    ): MutableList<Opt> {
        val options = ArrayList<Opt>()
        // Fingerprint matches first: they identify this exact recording.
        for (c in fp) {
            if (c.releases.isEmpty()) {
                options.add(Opt(c.title, "${c.artist} · AcoustID", null, "fp|${c.recordingId}|") {
                    TagData(title = c.title, artist = c.artist, mbRecordingId = c.recordingId)
                })
            }
            for (r in c.releases) {
                val yr = r.date.take(4)
                val meta = listOf(yr, r.country).filter { it.isNotBlank() }.joinToString(", ")
                options.add(Opt(c.title, "${c.artist} — ${r.title} ($meta) · AcoustID",
                    thumbUrl(MbClient.coverUrl(r.id)), "fp|${c.recordingId}|${r.id}") {
                    MbClient.buildTag(c, r)
                })
            }
        }
        for (c in mb) {
            if (c.releases.isEmpty()) {
                options.add(Opt(c.title, c.artist, null, "mb|${c.recordingId}|") {
                    TagData(title = c.title, artist = c.artist, mbRecordingId = c.recordingId)
                })
            }
            for (r in c.releases) {
                val yr = r.date.take(4)
                val meta = listOf(yr, r.country).filter { it.isNotBlank() }.joinToString(", ")
                options.add(Opt(c.title, "${c.artist} — ${r.title} ($meta)", thumbUrl(MbClient.coverUrl(r.id)), "mb|${c.recordingId}|${r.id}") {
                    MbClient.buildTag(c, r)
                })
            }
        }
        for (s in at) {
            val animePart = when {
                s.anime.isBlank() -> ""
                s.year.isNotBlank() -> " — ${s.anime} (${s.year})"
                else -> " — ${s.anime}"
            }
            val labelPart = if (s.themeLabel.isNotBlank()) " · ${s.themeLabel}" else ""
            options.add(Opt(s.title, "${s.artist}$animePart$labelPart · AnimeThemes", null, "at|${s.title}|${s.artist}|${s.anime}") {
                s.toTag()
            })
        }
        for (t in itunes) {
            val yr = if (t.year.isNotBlank()) " (${t.year})" else ""
            options.add(Opt(t.title, "${t.artist} — ${t.album}$yr · iTunes",
                t.artworkUrl.takeIf { it.isNotBlank() }?.let { thumbUrl(it) }, "itunes|${t.title}|${t.artist}|${t.album}") {
                ItunesClient.buildTag(t)
            })
        }
        for (t in deezer) {
            options.add(Opt(t.title, "${t.artist} — ${t.album} · Deezer",
                t.coverUrl.takeIf { it.isNotBlank() }?.let { thumbUrl(it) }, "deezer|${t.title}|${t.artist}|${t.album}") {
                DeezerClient.buildTag(t)
            })
        }
        for (t in vgmdb) {
            val yr = if (t.year.isNotBlank()) " (${t.year})" else ""
            options.add(Opt(t.title, "${t.artist} — ${t.album}$yr · VGMdb",
                t.coverThumbUrl.ifBlank { null }, "vgmdb|${t.title}|${t.artist}|${t.album}") {
                VgmdbClient.buildTag(t)
            })
        }
        for (t in audius) {
            val yr = if (t.year.isNotBlank()) " (${t.year})" else ""
            options.add(Opt(t.title, "${t.artist}$yr · Audius",
                t.coverThumbUrl.ifBlank { null }, "audius|${t.title}|${t.artist}") {
                AudiusClient.buildTag(t)
            })
        }
        for (r in ndl) {
            val yr = if (r.year.isNotBlank()) " (${r.year})" else ""
            options.add(Opt(r.album, "${r.artist}$yr · NDL", null, "ndl|${r.album}|${r.artist}") {
                NdlClient.buildTag(r)
            })
        }
        return options
    }

    /**
     * Shows the candidate chooser for [options] and returns a function
     * that appends more candidates later (progressive search results).
     */
    private fun openChooser(
        activity: Activity,
        currentTag: TagData?,
        options: MutableList<Opt>,
        onSkip: (() -> Unit)?,
        bulk: Boolean,
        onPicked: (TagData) -> Unit,
        trackKey: String = "",
        gen: Int = genCounter.get()
    ): (List<Opt>) -> Unit {
        val d = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
        // A candidate chosen for this same file before is offered first.
        val prefs = activity.getSharedPreferences("ototag", android.content.Context.MODE_PRIVATE)
        if (trackKey.isNotBlank()) {
            val remembered = (prefs.getString("cand_memory", "") ?: "")
                .split("\n").firstOrNull { it.startsWith(trackKey + "\t") }
                ?.substringAfter("\t")
            if (remembered != null) {
                val idx = options.indexOfFirst { it.key == remembered }
                if (idx >= 0) {
                    val o = options.removeAt(idx)
                    o.sub = o.sub + " · " + Strings.t("prev_choice")
                    options.add(0, o)
                }
            }
        }
        var adapterRef: android.widget.ArrayAdapter<Opt>? = null
        val refreshIcons = { activity.runOnUiThread { adapterRef?.notifyDataSetChanged() } }
        // Start fetching every candidate's cover right away, not on scroll.
        for (o in options) o.iconUrl?.let { loadIcon(it, refreshIcons) }
        val adapter = object : android.widget.ArrayAdapter<Opt>(activity, 0, options) {
            override fun getView(pos: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                val o = options[pos]
                val row = android.widget.LinearLayout(activity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(d(12), d(10), d(16), d(10))
                }
                row.addView(android.widget.ImageView(activity).apply {
                    layoutParams = android.widget.LinearLayout.LayoutParams(d(52), d(52))
                    scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    val url = o.iconUrl
                    val bmp = if (url != null) iconCache[url] else null
                    if (bmp != null) setImageBitmap(bmp)
                    else {
                        setImageBitmap(Ui.noCoverBitmap())
                        if (url != null) loadIcon(url, refreshIcons)
                    }
                })
                val texts = android.widget.LinearLayout(activity).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    setPadding(d(12), 0, 0, 0)
                }
                texts.addView(android.widget.TextView(activity).apply {
                    text = o.title; textSize = 16f
                    setTextColor(Ui.INK)
                })
                texts.addView(android.widget.TextView(activity).apply {
                    // Candidates without any cover art say so on the row.
                    text = if (o.iconUrl == null)
                        o.sub + " · " + Strings.t("cand_no_cover") else o.sub
                    textSize = 13f
                    setTextColor(Ui.SUB)
                })
                row.addView(texts)
                return row
            }
        }
        adapterRef = adapter
        val listView = android.widget.ListView(activity).apply {
            this.adapter = adapter
            dividerHeight = 1
        }
        // A Cancel button sits at the bottom of the candidate list;
        // closing the dialog (cancel / back key / outside tap) without
        // picking counts as skipping this file.
        val dlg = AlertDialog.Builder(activity)
            .setTitle(Strings.t("candidates"))
            .setView(listView)
            .setNegativeButton(Strings.t("cancel"), null)
            .create()
        var picked = false
        activeChooser = dlg
        dlg.setOnDismissListener {
            if (activeChooser === dlg) activeChooser = null
            // The chooser is gone: its cover thumbnails are not needed
            // anymore and the memory goes back to the list.
            iconCache.clear()
            // A superseded search's dismissal must not advance the
            // bulk chain: the new search owns it now.
            if (!picked && gen == genCounter.get()) onSkip?.invoke()
        }
        listView.setOnItemClickListener { _, _, which, _ ->
            picked = true
            val chosen = options[which]
            if (trackKey.isNotBlank()) {
                val lines = (prefs.getString("cand_memory", "") ?: "")
                    .split("\n").filter { it.isNotBlank() && !it.startsWith(trackKey + "\t") }
                prefs.edit().putString("cand_memory",
                    (listOf(trackKey + "\t" + chosen.key) + lines).take(200)
                        .joinToString("\n")).apply()
            }
            dlg.dismiss()
            val progress = showProgress(activity, Strings.t("working"), null, null)
            thread {
                try {
                    val built = chosen.build()
                    activity.runOnUiThread {
                        progress.dismiss()
                        if (gen == genCounter.get())
                            showDiff(activity, currentTag, built, onPicked, onSkip)
                    }
                } catch (e: Exception) {
                    activity.runOnUiThread {
                        progress.dismiss()
                        if (gen == genCounter.get()) {
                            Ui.failDialog(activity, "${e.javaClass.simpleName}: ${e.message}")
                            onSkip?.invoke()
                        }
                    }
                }
            }
        }
        // Late sources append their candidates to the open chooser.
        val append: (List<Opt>) -> Unit = { more ->
            if (more.isNotEmpty() && dlg.isShowing && gen == genCounter.get()) {
                for (o in more) o.iconUrl?.let { loadIcon(it, refreshIcons) }
                options.addAll(more)
                adapter.notifyDataSetChanged()
            }
        }
        dlg.show()
        return append
    }

    /**
     * Pre-apply preview: what the chosen candidate will change versus
     * the file's current tag. Applying proceeds to onPicked with the raw
     * candidate; the caller still does its own partial merge.
     */
    private fun showDiff(
        activity: Activity,
        currentTag: TagData?,
        built: TagData,
        onPicked: (TagData) -> Unit,
        onSkip: (() -> Unit)?
    ) {
        val old = currentTag ?: TagData()
        val merged = if (built.partial) built.mergedOver(old) else built
        val changes = com.yyoo.ototag.core.TagDiff.changes(old, merged)
        if (changes.isEmpty()) {
            AlertDialog.Builder(activity)
                .setTitle(Strings.t("diff_title"))
                .setMessage(Strings.t("no_change"))
                .setPositiveButton(Strings.t("apply")) { _, _ -> onPicked(built) }
                .setNegativeButton(Strings.t("cancel")) { _, _ -> onSkip?.invoke() }
                .show()
            return
        }
        // Per-field pick: for each change, choose the Before value
        // or the After value (After is preselected).
        val d = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(20), d(8), d(20), d(4))
        }
        col.addView(TextView(activity).apply {
            text = Strings.t("pick_changes")
            textSize = 15f
        })
        // The "After" radio of each change, in order.
        val boxes = ArrayList<android.widget.RadioButton>()
        for (c in changes) {
            col.addView(TextView(activity).apply {
                text = Strings.t(c.key)
                textSize = 17f
                setPadding(0, d(10), 0, 0)
            })
            val group = android.widget.RadioGroup(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            val beforeText = if (c.key == "cover" || c.key == "lyrics")
                "${Strings.t("before")}: ${Strings.t(c.key)}"
            else "${Strings.t("before")}: ${c.before.ifBlank { "—" }}"
            val afterText = if (c.key == "cover" || c.key == "lyrics")
                "${Strings.t("after")}: ${Strings.t(c.key)}"
            else "${Strings.t("after")}: ${c.after.ifBlank { "—" }}"
            group.addView(android.widget.RadioButton(activity).apply {
                text = beforeText
                textSize = 16f
            })
            val rbAfter = android.widget.RadioButton(activity).apply {
                text = afterText
                textSize = 16f
                isChecked = true
            }
            group.addView(rbAfter)
            boxes.add(rbAfter)
            col.addView(group)
        }
        val scroll = android.widget.ScrollView(activity).apply { addView(col) }
        AlertDialog.Builder(activity)
            .setTitle(Strings.t("diff_title"))
            .setView(scroll)
            .setPositiveButton(Strings.t("apply")) { _, _ ->
                val picked = changes
                    .filterIndexed { i, _ -> boxes[i].isChecked }
                    .map { it.key }.toSet()
                val filtered = com.yyoo.ototag.core.TagDiff
                    .applyChanges(old, merged, changes, picked)
                // The merge is resolved here; downstream writes as-is.
                filtered.partial = false
                onPicked(filtered)
            }
            .setNegativeButton(Strings.t("cancel")) { _, _ -> onSkip?.invoke() }
            .show()
    }
}
