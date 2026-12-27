package com.lamboorg.stickycards.data

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/** One audio file for a word. kind: s = standard-accent recording, k = Kansai-accent recording, v = VOICEVOX, K = kanji readings. */
class VoiceClip(val kind: Char, val pack: String, val file: String)

class PackInfo(val id: String, val name: String, val file: String, val bytes: Long, val files: Int, val words: Int) {
    /** 例文の音声 (example sentences) rather than words. */
    val sentences: Boolean get() = id.length >= 2 && id[0] == 's' && id[1].isDigit()
}

/** Where a clip's sound is: a downloaded file, or a slice of the audio built into the APK. */
class AudioRef(val file: File?, val offset: Long = 0, val length: Long = 0)

/** A sentence clip, or why there is none. */
class SentenceAudio(val ref: AudioRef?, val offline: Boolean)

/**
 * Real pronunciation audio (Kanji alive + WaniKani recordings, VOICEVOX for the rest). Every clip's reading was
 * checked against the dictionary when the packs were built.
 * Release builds carry all of it in assets/audio (audio.bin + audio.idx, see tools/bundle_audio.py), so nothing is
 * downloaded. Builds without it (debug) fall back to downloading packs from the repo's `audio` branch.
 */
class Voice(private val ctx: Context) {
    companion object {
        /** The repo is renamed sticky-cards -> fusen; GitHub redirects the old name, but try both directly. */
        val BASES = listOf(
            "https://raw.githubusercontent.com/Lamboorg/fusen/audio/",
            "https://raw.githubusercontent.com/Lamboorg/sticky-cards/audio/",
        )

        /** Must match ID_SALT in tools/audio/build_sentences.py (ids never change; see sentencesVersion). */
        private const val ID_SALT = "S2"

        private const val BUNDLE = "audio"

        /** File id of an example sentence's clip. */
        fun sentenceId(ja: String): String {
            val d = java.security.MessageDigest.getInstance("SHA-1").digest("$ID_SALT\t$ja".toByteArray(Charsets.UTF_8))
            return d.joinToString("") { "%02x".format(it) }.take(14)
        }
    }

    private val dir = File(ctx.filesDir, "audio").apply { mkdirs() }

    /** Sentence clips fetched one by one when tapped (each is a few KB). */
    private val sentenceCache = File(dir, "sentences").apply { mkdirs() }

    @Volatile
    private var index: Map<String, List<VoiceClip>>? = null

    /** key -> (offset shl 24) or length in assets/audio/audio.bin; null when the APK has no built-in audio. */
    @Volatile
    private var bundle: Map<String, Long>? = null

    /** All the audio is inside the app (no downloads). */
    val bundled: Boolean get() = bundle != null

    var packs by mutableStateOf<List<PackInfo>>(emptyList())
        private set
    var voiceCredit by mutableStateOf<String?>(null)
        private set

    /** Bumped when packs are installed or removed, so screens refresh. */
    var installedRev by mutableStateOf(0)
        private set

    private var player: MediaPlayer? = null

    init {
        try {
            loadLocal()
        } catch (e: Exception) {
            // no packs yet
        }
    }

    private fun hira(s: String) = Kana.toHiragana(s).replace('～', '〜')
    private fun norm(s: String) = s.replace('～', '〜').trim()
    private fun key(word: String, reading: String) = norm(word) + "\t" + hira(reading)

    private fun loadLocal() {
        val m = File(dir, "manifest.json")
        if (m.exists()) parseManifest(m.readText())
        val f = File(dir, "index.tsv")
        if (f.exists()) f.bufferedReader().useLines { parseIndex(it) }
    }

    private fun parseIndex(lines: Sequence<String>) {
        val map = HashMap<String, MutableList<VoiceClip>>()
        for (line in lines) {
            val p = line.split('\t')
            if (p.size >= 5 && p[2].isNotEmpty()) {
                val k = if (p[2] == "K") "K\t" + p[0] else key(p[0], p[1])
                map.getOrPut(k) { ArrayList() } += VoiceClip(p[2][0], p[3], p[4])
            }
        }
        index = map
    }

    /**
     * Loads the built-in audio's index (IO thread, once at start). Packs that older versions downloaded are
     * duplicates then, so they're deleted.
     */
    fun prepare() {
        if (bundle != null) return
        val map = HashMap<String, Long>(65_536)
        try {
            ctx.assets.open("$BUNDLE/audio.idx").bufferedReader().useLines { lines ->
                for (line in lines) {
                    val a = line.indexOf('\t')
                    val b = line.indexOf('\t', a + 1)
                    if (a <= 0 || b <= a) continue
                    val off = line.substring(a + 1, b).toLongOrNull() ?: continue
                    val len = line.substring(b + 1).toLongOrNull() ?: continue
                    map[line.substring(0, a)] = (off shl 24) or len
                }
            }
            if (map.isEmpty()) return
            ctx.assets.open("$BUNDLE/index.tsv").bufferedReader().useLines { parseIndex(it) }
            dir.listFiles()?.forEach { it.deleteRecursively() }
            parseManifest(ctx.assets.open("$BUNDLE/manifest.json").use { it.readBytes().toString(Charsets.UTF_8) }, cache = false)
        } catch (e: java.io.IOException) {
            return // no built-in audio in this build
        }
        bundle = map
        installedRev++
    }

    private fun slice(v: Long) = AudioRef(null, v ushr 24, v and 0xFFFFFFL)

    private fun parseManifest(text: String, cache: Boolean = true) {
        val o = JSONObject(text)
        // the sentence clips were rebuilt (better readings): forget the ones fetched before
        val sv = o.optJSONObject("sentences")?.optString("version").orEmpty()
        val mark = File(sentenceCache, "version")
        val had = if (cache && mark.exists()) mark.readText() else ""
        if (cache && sv.isNotEmpty() && sv != had) {
            sentenceCache.listFiles()?.forEach { if (it.name.endsWith(".ogg")) it.delete() }
            mark.writeText(sv)
        }
        voiceCredit = o.optString("voice").takeIf { it.isNotEmpty() && it != "null" }
        val a = o.optJSONArray("packs") ?: return
        packs = (0 until a.length()).map { i ->
            val p = a.getJSONObject(i)
            PackInfo(p.getString("id"), p.optString("name"), p.getString("file"), p.optLong("bytes"), p.optInt("files"), p.optInt("words"))
        }
    }

    val hasIndex: Boolean get() = index != null

    fun isInstalled(pack: String) = bundle != null || File(dir, "$pack/.done").exists()

    private fun get(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "Fusen")
        if (c.responseCode !in 200..299) {
            c.disconnect()
            throw java.io.IOException("HTTP ${c.responseCode}")
        }
        return c
    }

    @Volatile
    private var baseIndex = 0

    /** GET a file from the audio branch, trying the repo's new name first, then the old one. */
    private fun fetch(path: String): HttpURLConnection {
        var missing: java.io.IOException? = null
        var other: java.io.IOException? = null
        for (k in BASES.indices) {
            val i = (baseIndex + k) % BASES.size
            try {
                val c = get(BASES[i] + path)
                baseIndex = i
                return c
            } catch (e: java.io.IOException) {
                if (e.message?.startsWith("HTTP 4") == true) missing = e else other = e
            }
        }
        // a 404 means the file isn't there; anything else (only) means no connection
        throw missing ?: other ?: java.io.IOException("no connection")
    }

    /** Fetches the pack list and the word index (small). */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        if (bundle != null) return@withContext
        val manifest = fetch("manifest.json").let { c -> try { c.inputStream.readBytes().toString(Charsets.UTF_8) } finally { c.disconnect() } }
        val tmp = File(dir, "index.tsv.tmp")
        fetch("index.tsv").let { c -> try { c.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } } } finally { c.disconnect() } }
        tmp.renameTo(File(dir, "index.tsv"))
        File(dir, "manifest.json").writeText(manifest)
        loadLocal()
    }

    suspend fun download(p: PackInfo, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val target = File(dir, p.id)
        val zip = File(dir, p.id + ".zip.part")
        val c = fetch(p.file)
        try {
            val total = if (c.contentLengthLong > 0) c.contentLengthLong else p.bytes
            c.inputStream.use { inp ->
                zip.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var n = 0L
                    while (true) {
                        val r = inp.read(buf)
                        if (r < 0) break
                        out.write(buf, 0, r)
                        n += r
                        if (total > 0) onProgress((n.toFloat() / total).coerceAtMost(0.99f))
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        target.deleteRecursively()
        target.mkdirs()
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val name = File(e.name).name
                if (e.isDirectory || name.isEmpty()) continue
                File(target, name).outputStream().use { z.copyTo(it) }
            }
        }
        zip.delete()
        File(target, ".done").writeText(p.bytes.toString())
        onProgress(1f)
        withContext(Dispatchers.Main) { installedRev++ }
    }

    fun delete(p: PackInfo) {
        File(dir, p.id).deleteRecursively()
        installedRev++
    }

    /**
     * The clip of an example sentence (VOICEVOX, every reading checked when it was built): from an installed
     * 例文 pack, from the cache, or downloaded now. file is null when the sentence has no clip (or we're offline).
     */
    suspend fun sentenceAudio(ja: String): SentenceAudio = withContext(Dispatchers.IO) {
        val id = sentenceId(ja)
        bundle?.let { b -> return@withContext SentenceAudio(b["s/$id"]?.let { slice(it) }, false) }
        for (p in packs) {
            if (!p.sentences) continue
            val f = File(dir, "${p.id}/$id.ogg")
            if (f.exists()) return@withContext SentenceAudio(AudioRef(f), false)
        }
        val cached = File(sentenceCache, "$id.ogg")
        if (cached.exists() && cached.length() > 0) return@withContext SentenceAudio(AudioRef(cached), false)
        try {
            val c = fetch("s/${id.take(2)}/$id.ogg")
            val tmp = File(sentenceCache, "$id.part")
            try {
                c.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
            } finally {
                c.disconnect()
            }
            if (tmp.length() > 0 && tmp.renameTo(cached)) SentenceAudio(AudioRef(cached), false) else SentenceAudio(null, false)
        } catch (e: java.io.IOException) {
            // "HTTP 404": this sentence has no clip; anything else: no connection
            SentenceAudio(null, e.message?.startsWith("HTTP 4") != true)
        }
    }

    fun installedBytes(): Long = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    private fun pick(clips: List<VoiceClip>, kansai: Boolean): List<VoiceClip> {
        val order = if (kansai) "skv" else "sv"
        return clips.filter { it.kind in order }.sortedBy { order.indexOf(it.kind) }
    }

    /** Clips for a word, best first. forms = other spellings of the same dictionary entry. */
    fun clipsFor(word: String, reading: String, forms: List<String>, kansai: Boolean): List<VoiceClip> {
        val idx = index ?: return emptyList()
        val r = reading.ifEmpty { word }
        val keys = LinkedHashSet<String>()
        keys += key(word, r)
        keys += key(word.trimStart('〜'), r.trimStart('〜'))
        for (f in forms) keys += key(f, r)
        val all = keys.flatMap { idx[it].orEmpty() }.distinctBy { it.file }
        return pick(all, kansai)
    }

    fun kanjiClip(ch: String): VoiceClip? = index?.get("K\t$ch")?.firstOrNull()

    /** The clip's sound: built in, or a downloaded pack's file; null when its pack isn't downloaded. */
    fun refOf(c: VoiceClip): AudioRef? {
        bundle?.let { b -> return b["${c.pack}/${c.file}"]?.let { slice(it) } }
        return File(dir, "${c.pack}/${c.file}.ogg").takeIf { it.exists() }?.let { AudioRef(it) }
    }

    fun packOf(c: VoiceClip): PackInfo? = packs.firstOrNull { it.id == c.pack }

    fun play(ref: AudioRef, times: Int) {
        stop()
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            val f = ref.file
            if (f != null) {
                mp.setDataSource(f.path)
            } else {
                // a slice of the uncompressed audio.bin inside the APK; the descriptor can be closed right after
                ctx.assets.openFd("$BUNDLE/audio.bin").use { afd ->
                    mp.setDataSource(afd.fileDescriptor, afd.startOffset + ref.offset, ref.length)
                }
            }
            var left = times.coerceAtLeast(1)
            mp.setOnPreparedListener { it.start() }
            mp.setOnCompletionListener {
                left--
                if (left > 0) {
                    it.seekTo(0)
                    it.start()
                } else {
                    it.release()
                    if (player === it) player = null
                }
            }
            mp.setOnErrorListener { p, _, _ ->
                p.release()
                if (player === p) player = null
                true
            }
            player = mp
            mp.prepareAsync()
        } catch (e: Exception) {
            mp.release()
        }
    }

    fun stop() {
        try {
            player?.release()
        } catch (e: Exception) {
            // already released
        }
        player = null
    }
}
