package com.voxfeed.app.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Shared-storage bridge with VoxDeck:
 *  - indexes audio files in /storage/emulated/0/Movies/VoxFeed/ (no duplicates, matched by filename),
 *  - mirrors every playlist to Movies/VoxFeed/Playlists/<name>.m3u (relative filenames only),
 *  - imports new/modified .m3u files back into playlists.
 * Needs All-files access (API 30+) or legacy storage permissions (API 26-29).
 */
object SharedLibrary {
    private const val TAG = "SharedLibrary"
    const val LIBRARY_PLAYLIST = "VoxFeed Library"
    private val AUDIO_EXT = setOf("mp3", "flac", "wav", "m4a", "ogg")

    val root: File get() = File(Environment.getExternalStorageDirectory(), "Movies/VoxFeed")
    val playlistsDir: File get() = File(root, "Playlists")

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var syncJob: Job? = null

    fun hasAccess(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** Starts the background exporter: any playlist/track change is written to .m3u (debounced). */
    @OptIn(FlowPreview::class)
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(this) {
            if (syncJob?.isActive == true) return
            val dao = VoxDatabase.get(app).musicDao()
            syncJob = scope.launch {
                combine(dao.observePlaylists(), dao.observeAllTracks()) { _, _ -> }
                    .debounce(1000)
                    .collect {
                        if (hasAccess(app)) runCatching { mutex.withLock { export(app) } }
                            .onFailure { Log.e(TAG, "m3u export failed", it) }
                    }
            }
        }
    }

    /** Scan shared folder, import changed .m3u files, then re-export. Safe to call repeatedly. */
    suspend fun refresh(ctx: Context): String = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        if (!hasAccess(app)) return@withContext "File access not granted"
        try {
            mutex.withLock {
                val added = scan(app)
                val imported = importPlaylists(app)
                export(app)
                "Shared library: $added new track(s), $imported playlist(s) synced"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "refresh failed", e)
            "Shared scan failed: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun launchRefresh(ctx: Context) { scope.launch { refresh(ctx) } }

    // ---------------------------------------------------------------- genre

    private val tagMutex = Mutex()

    private fun resolveFile(ctx: Context, uri: String): File? {
        val u = Uri.parse(uri)
        return when (u.scheme) {
            "file" -> u.path?.let(::File)
            "content" -> runCatching {
                ctx.contentResolver.query(u, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull()?.let(::File)
            else -> null
        }
    }

    /**
     * Saves [genre] to the database, then writes it into the embedded GENRE tag of the downloaded file(s)
     * (temp file + atomic rename) and triggers an immediate MediaStore rescan. The DB write always happens;
     * a tag failure never rolls it back. Returns a short status message for the banner.
     */
    suspend fun setGenre(ctx: Context, track: MusicTrackEntity, genre: String): String = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val dao = VoxDatabase.get(app).musicDao()
        dao.setGenreBySource(track.sourceUrl, genre)
        val label = "Genre: $genre"
        val uris = (dao.getAllTracks().filter { it.sourceUrl == track.sourceUrl }.mapNotNull { it.localUri } + listOfNotNull(track.localUri)).distinct()
        if (uris.isEmpty()) return@withContext label
        val tag = if (genre == MusicDao.GENRE_NONE) null else genre
        // Don't let a dismissed dialog cancel mid-write; the rename is atomic either way.
        withContext(NonCancellable) {
            tagMutex.withLock {
                var written = 0; var unsupported = 0; var failed = 0
                for (uri in uris.mapNotNull { resolveFile(app, it) }.distinct()) {
                    try {
                        if (!uri.isFile || !uri.canWrite() || uri.absoluteFile.parentFile?.canWrite() != true) { failed++; continue }
                        when (GenreTagger.writeGenre(uri, tag)) {
                            GenreTagger.Outcome.WRITTEN -> {
                                written++
                                android.media.MediaScannerConnection.scanFile(app, arrayOf(uri.absolutePath), null, null)
                            }
                            GenreTagger.Outcome.UNCHANGED -> {}
                            GenreTagger.Outcome.UNSUPPORTED -> unsupported++
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "genre tag write failed for ${uri.name}", e); failed++
                    }
                }
                when {
                    failed > 0 -> "$label (saved; file tag not written)"
                    unsupported > 0 -> "$label (saved; format has no tag support)"
                    else -> label
                }
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun m3uName(playlist: String) = MusicDownloader.sanitize(playlist) + ".m3u"

    private fun fileNameOf(ctx: Context, uri: String?, cache: MutableMap<String, String?>): String? {
        if (uri == null) return null
        if (cache.containsKey(uri)) return cache[uri]
        val u = Uri.parse(uri)
        val name = if (u.scheme == "file") u.lastPathSegment
        else runCatching {
            ctx.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        cache[uri] = name
        return name
    }

    // ---------------------------------------------------------------- scan

    private suspend fun scan(ctx: Context): Int {
        val dao = VoxDatabase.get(ctx).musicDao()
        root.mkdirs()
        dao.ensureDefaultPlaylist()
        val cache = HashMap<String, String?>()
        val tracks = dao.getAllTracks()
        val known = HashSet<String>()
        tracks.forEach { fileNameOf(ctx, it.localUri, cache)?.lowercase()?.let(known::add) }

        val skip = playlistsDir
        val files = root.walkTopDown()
            .onEnter { it != skip && !it.name.startsWith(".") }
            .filter { it.isFile && !it.name.startsWith(".") && it.extension.lowercase() in AUDIO_EXT }
            .toList()
        val fresh = files.filter { known.add(it.name.lowercase()) }

        // Drop library entries whose file was deleted from shared storage.
        val lib = dao.findPlaylistByName(LIBRARY_PLAYLIST)
        if (lib != null) {
            dao.getTracks(lib.id).forEach { t ->
                val u = t.localUri?.let(Uri::parse)
                if (u?.scheme == "file" && u.path?.let { File(it).exists() } == false) dao.deleteTrack(t.id)
            }
        }
        if (fresh.isEmpty()) return 0
        val target = dao.getOrCreatePlaylist(LIBRARY_PLAYLIST)
        dao.appendTracks(target.id, fresh.map { f ->
            val uri = Uri.fromFile(f).toString()
            val (title, artist, dur) = readMeta(f)
            MusicTrackEntity(
                playlistId = target.id, title = title, artist = artist, durationMs = dur,
                sourceUrl = uri, thumbnailUrl = null, localUri = uri, position = 0
            )
        })
        return fresh.size
    }

    private fun readMeta(f: File): Triple<String, String, Long> {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.absolutePath)
            val title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
            val artist = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            Triple(title ?: f.nameWithoutExtension, artist ?: "Unknown Artist", dur)
        } catch (e: Exception) {
            Triple(f.nameWithoutExtension, "Unknown Artist", 0L)
        } finally {
            runCatching { r.release() }
        }
    }

    // ---------------------------------------------------------------- export

    private fun render(list: List<MusicTrackEntity>, names: List<String?>): String {
        val sb = StringBuilder("#EXTM3U\n")
        list.forEachIndexed { i, t ->
            val fn = names[i] ?: return@forEachIndexed // not cached: no filename to reference
            val label = if (t.artist.isBlank() || t.artist == "null") t.title else "${t.artist} - ${t.title}"
            sb.append("#EXTINF:").append(t.durationMs / 1000).append(',').append(label.replace('\n', ' ')).append('\n')
            sb.append(fn).append('\n')
        }
        return sb.toString()
    }

    private suspend fun export(ctx: Context) {
        val dao = VoxDatabase.get(ctx).musicDao()
        val prefs = ctx.getSharedPreferences("m3u_sync", Context.MODE_PRIVATE)
        val dir = playlistsDir.apply { mkdirs() }
        val playlists = dao.getPlaylists().filter { it.name != LIBRARY_PLAYLIST }
        val byPlaylist = dao.getAllTracks().groupBy { it.playlistId }
        val cache = HashMap<String, String?>()
        val ed = prefs.edit()

        // Deleted / renamed playlists.
        prefs.all.keys.filter { it.startsWith("id.") }.forEach { key ->
            val id = key.removePrefix("id.").toLongOrNull()
            val oldName = prefs.getString(key, null)
            if (id == null || oldName == null) return@forEach
            val old = File(dir, m3uName(oldName))
            val pl = playlists.firstOrNull { it.id == id }
            if (pl == null) {
                old.delete(); ed.remove(key).remove("mt." + old.name)
            } else if (pl.name != oldName) {
                val neu = File(dir, m3uName(pl.name))
                if (old.name != neu.name) {
                    if (old.exists() && !neu.exists()) {
                        val mt = prefs.getLong("mt." + old.name, -1L)
                        if (old.renameTo(neu)) ed.putLong("mt." + neu.name, if (mt == -1L) neu.lastModified() else mt)
                    } else if (old.exists()) old.delete()
                    ed.remove("mt." + old.name)
                }
                ed.putString(key, pl.name)
            }
        }
        ed.apply()

        for (pl in playlists) {
            val f = File(dir, m3uName(pl.name))
            // File changed outside VoxPlayer and not imported yet: never overwrite it.
            if (f.exists() && f.lastModified() != prefs.getLong("mt." + f.name, -1L)) continue
            val list = byPlaylist[pl.id].orEmpty()
            val text = render(list, list.map { fileNameOf(ctx, it.localUri, cache) })
            if (!f.exists() || f.readText(Charsets.UTF_8) != text) f.writeText(text, Charsets.UTF_8)
            prefs.edit().putLong("mt." + f.name, f.lastModified()).putString("id.${pl.id}", pl.name).apply()
        }
    }

    // ---------------------------------------------------------------- import

    private fun parseM3u(f: File): List<String> =
        f.readText(Charsets.UTF_8).removePrefix("\uFEFF").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { runCatching { Uri.decode(it) }.getOrDefault(it).replace('\\', '/').substringAfterLast('/') }
            .toList()

    private suspend fun importPlaylists(ctx: Context): Int {
        val db = VoxDatabase.get(ctx)
        val dao = db.musicDao()
        val prefs = ctx.getSharedPreferences("m3u_sync", Context.MODE_PRIVATE)
        val dir = playlistsDir
        val files = dir.listFiles { f -> f.isFile && (f.extension.equals("m3u", true) || f.extension.equals("m3u8", true)) }
            ?: return 0
        var changed = 0
        val cache = HashMap<String, String?>()
        for (f in files) {
            if (f.lastModified() == prefs.getLong("mt." + f.name, -1L)) continue
            val name = f.nameWithoutExtension
            if (name == LIBRARY_PLAYLIST || name.isBlank()) { prefs.edit().putLong("mt." + f.name, f.lastModified()).apply(); continue }
            val entries = runCatching { parseM3u(f) }.getOrNull()
            if (entries == null) { Log.e(TAG, "bad m3u ${f.name}"); continue }

            val all = dao.getAllTracks()
            val byName = HashMap<String, MusicTrackEntity>()
            all.forEach { t -> fileNameOf(ctx, t.localUri, cache)?.lowercase()?.let { byName.putIfAbsent(it, t) } }
            val pl = dao.findPlaylistByName(name)
                ?: MusicPlaylistEntity(name = name, createdAt = System.currentTimeMillis()).let { it.copy(id = dao.insertPlaylist(it)) }
            val existing = dao.getTracks(pl.id)
            val inPlaylist = HashMap<String, MusicTrackEntity>()
            existing.forEach { t -> fileNameOf(ctx, t.localUri, cache)?.lowercase()?.let { inPlaylist.putIfAbsent(it, t) } }
            val desired = LinkedHashMap<String, MusicTrackEntity>()
            var missing = 0
            for (e in entries) {
                val key = e.lowercase()
                val t = inPlaylist[key] ?: byName[key]
                if (t == null) missing++ else desired.putIfAbsent(key, t)
            }
            if (missing > 0) Log.w(TAG, "${f.name}: $missing entries not found in library")

            val currentIds = existing.filter { fileNameOf(ctx, it.localUri, cache) != null }.map { it.id }
            val sameOrder = desired.values.all { it.playlistId == pl.id } && desired.values.map { it.id } == currentIds
            if (!sameOrder) {
                db.withTransaction {
                    val keepUncached = existing.filter { fileNameOf(ctx, it.localUri, cache) == null }
                    val keepIds = desired.values.filter { it.playlistId == pl.id }.map { it.id }.toSet() + keepUncached.map { it.id }
                    existing.filter { it.id !in keepIds }.forEach { dao.deleteTrack(it.id) }
                    val ordered = ArrayList<Long>()
                    desired.values.forEach { t ->
                        ordered += if (t.playlistId == pl.id) t.id
                        else dao.insertTrack(t.copy(id = 0, playlistId = pl.id, position = 0))
                    }
                    keepUncached.forEach { ordered += it.id }
                    ordered.forEachIndexed { k, id -> dao.setPosition(id, k) }
                }
                changed++
            }
            prefs.edit().putLong("mt." + f.name, f.lastModified()).apply()
        }
        return changed
    }
}
