package com.saurav.pixelmusic.data.playlist

import android.content.Context
import android.net.Uri
import com.saurav.pixelmusic.data.model.Playlist
import com.saurav.pixelmusic.data.model.Song
import com.saurav.pixelmusic.data.repository.MusicRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.BufferedReader
import java.io.InputStreamReader
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class M3uManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val musicRepository: MusicRepository
) {

    private fun getSongExportPath(song: Song): String = song.path

    suspend fun parseM3u(
        uri: Uri,
        onProgress: (current: Int, total: Int, title: String, artist: String) -> Unit = { _, _, _, _ -> }
    ): Pair<String, List<String>> {
        var playlistName = "Imported Playlist"

        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (nameIndex != -1 && cursor.moveToFirst()) {
                playlistName = cursor.getString(nameIndex).removeSuffix(".m3u").removeSuffix(".m3u8")
            }
        }

        val entries = mutableListOf<M3uEntry>()
        context.contentResolver.openInputStream(uri)?.use { inputStream ->
            BufferedReader(InputStreamReader(inputStream)).use { reader ->
                var line: String?
                var lastExtInf: String? = null
                while (reader.readLine().also { line = it } != null) {
                    val trimmedLine = line?.trim() ?: continue
                    if (trimmedLine.isEmpty()) continue
                    if (trimmedLine.startsWith("#EXTINF:")) {
                        lastExtInf = trimmedLine
                        continue
                    }
                    if (trimmedLine.startsWith("#")) continue

                    val rawDecoded = try {
                        java.net.URLDecoder.decode(trimmedLine, "UTF-8")
                    } catch (e: Exception) {
                        trimmedLine
                    }
                    val decodedLine = when {
                        rawDecoded.startsWith("file:///") -> rawDecoded.removePrefix("file://")
                        rawDecoded.startsWith("file://") -> rawDecoded.removePrefix("file://")
                        else -> rawDecoded
                    }

                    var extTitle = ""
                    var extArtist = ""
                    var extDurationMs = 0L
                    lastExtInf?.let { extInf ->
                        val afterColon = extInf.substringAfter(":", "")
                        val durationStr = afterColon.substringBefore(",", "").trim().split(" ").firstOrNull()?.trimEnd() ?: ""
                        val secs = durationStr.toLongOrNull() ?: 0L
                        extDurationMs = secs * 1000L

                        val metaPart = extInf.substringAfter(",", "").trim()
                        if (metaPart.isNotBlank()) {
                            val dashIdx = metaPart.indexOf(" - ")
                            if (dashIdx > 0) {
                                extArtist = metaPart.substring(0, dashIdx).trim()
                                extTitle = metaPart.substring(dashIdx + 3).trim()
                            } else {
                                extTitle = metaPart.trim()
                            }
                        }
                    }
                    entries.add(M3uEntry(decodedLine, extTitle, extArtist, extDurationMs))
                    lastExtInf = null
                }
            }
        }

        val allSongs = musicRepository.getAllSongsOnce()
        val songsByPath = allSongs.associateBy { it.path }
        val songsByFileName = allSongs.groupBy { it.path.substringAfterLast("/").substringBeforeLast(".") }
        val songsByContentUriFileName = allSongs.groupBy { it.contentUriString.substringAfterLast("/") }
        val songsByTitleAndArtist = allSongs.groupBy { "${it.title.lowercase().trim()} - ${it.artist.lowercase().trim()}" }
        val songsByTitle = allSongs.groupBy { it.title.lowercase().trim() }

        val totalSongs = entries.size
        val resolvedIds = mutableListOf<String>()

        for ((index, entry) in entries.withIndex()) {
            val songByPath = songsByPath[entry.path]
            if (songByPath != null) {
                resolvedIds.add(songByPath.id)
                onProgress(index + 1, totalSongs, songByPath.title, songByPath.artist)
                continue
            }

            val fileName = entry.path.substringAfterLast("/").substringBeforeLast(".")
            val matchedByFile = songsByFileName[fileName]?.firstOrNull()
                ?: songsByContentUriFileName[fileName]?.firstOrNull()
            if (matchedByFile != null) {
                resolvedIds.add(matchedByFile.id)
                onProgress(index + 1, totalSongs, matchedByFile.title, matchedByFile.artist)
                continue
            }

            if (entry.extTitle.isNotBlank()) {
                val key = "${entry.extTitle.lowercase().trim()} - ${entry.extArtist.lowercase().trim()}"
                val matchByTitleAndArtist = songsByTitleAndArtist[key]?.firstOrNull()
                    ?: songsByTitle[entry.extTitle.lowercase().trim()]?.firstOrNull()
                if (matchByTitleAndArtist != null) {
                    resolvedIds.add(matchByTitleAndArtist.id)
                    onProgress(index + 1, totalSongs, matchByTitleAndArtist.title, matchByTitleAndArtist.artist)
                    continue
                }
            }
            onProgress(index + 1, totalSongs, entry.extTitle, entry.extArtist)
        }

        return Pair(playlistName, resolvedIds.distinct())
    }

    fun generateM3u(playlist: Playlist, songs: List<Song>): String {
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        for (song in songs) {
            sb.append("#EXTINF:${song.duration / 1000},${song.artist} - ${song.title}\n")
            sb.append("${getSongExportPath(song)}\n")
        }
        return sb.toString()
    }

    private fun escapeCsv(value: String): String {
        return if (value.contains(',') || value.contains('"') || value.contains('\n')) {
            '"' + value.replace("\"", "\"\"") + '"'
        } else value
    }

    fun generateCsv(songs: List<Song>): String {
        val sb = StringBuilder()
        sb.append("Title,Artist,Album,Duration (ms),Path\n")
        for (song in songs) {
            sb.append(escapeCsv(song.title)).append(',')
            sb.append(escapeCsv(song.artist)).append(',')
            sb.append(escapeCsv(song.album)).append(',')
            sb.append(song.duration).append(',')
            sb.append(escapeCsv(getSongExportPath(song))).append('\n')
        }
        return sb.toString()
    }

    suspend fun parseCsv(
        uri: Uri,
        onProgress: (current: Int, total: Int, title: String, artist: String) -> Unit = { _, _, _, _ -> }
    ): Pair<String, List<String>> {
        var playlistName = "Imported Playlist"

        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (nameIndex != -1 && cursor.moveToFirst()) {
                playlistName = cursor.getString(nameIndex).removeSuffix(".csv")
            }
        }

        val entries = mutableListOf<CsvEntry>()
        context.contentResolver.openInputStream(uri)?.use { inputStream ->
            BufferedReader(InputStreamReader(inputStream)).use { reader ->
                var isFirstLine = true
                var line: String?
                var titleIdx = 0
                var artistIdx = 1
                var albumIdx = 2
                var durationIdx = 3
                var pathIdx = 4

                while (reader.readLine().also { line = it } != null) {
                    val trimmedLine = line?.trim() ?: continue
                    if (trimmedLine.isEmpty()) continue
                    val cols = splitCsvRow(trimmedLine)

                    if (isFirstLine) {
                        isFirstLine = false
                        val lowercaseCols = cols.map { it.lowercase().trim() }
                        val t = lowercaseCols.indexOfFirst { it in listOf("title", "track", "track name", "name", "song", "song name", "trackname") }
                        val a = lowercaseCols.indexOfFirst { it in listOf("artist", "artist name", "artists", "artistname") }
                        val al = lowercaseCols.indexOfFirst { it in listOf("album", "album name", "album title", "albumname") }
                        val d = lowercaseCols.indexOfFirst { it in listOf("duration", "duration (ms)", "length", "time", "durationms") }
                        val p = lowercaseCols.indexOfFirst { it in listOf("path", "file", "filepath", "uri", "url", "location") }

                        if (t != -1 || a != -1) {
                            if (t != -1) titleIdx = t
                            if (a != -1) artistIdx = a
                            if (al != -1) albumIdx = al
                            if (d != -1) durationIdx = d
                            if (p != -1) pathIdx = p
                            continue
                        }
                    }

                    val title = cols.getOrNull(titleIdx)?.trim() ?: ""
                    val artist = cols.getOrNull(artistIdx)?.trim() ?: ""
                    val album = cols.getOrNull(albumIdx)?.trim() ?: ""
                    val durationStr = if (durationIdx != -1) cols.getOrNull(durationIdx)?.trim() ?: "" else ""
                    val rawPath = if (pathIdx != -1) cols.getOrNull(pathIdx)?.trim() ?: "" else ""
                    val path = try {
                        java.net.URLDecoder.decode(rawPath, "UTF-8")
                    } catch (e: Exception) {
                        rawPath
                    }

                    if (title.isBlank() && path.isBlank()) continue
                    entries.add(CsvEntry(title, artist, album, durationStr, path))
                }
            }
        }

        val allSongs = musicRepository.getAllSongsOnce()
        val songsByPath = allSongs.associateBy { it.path }
        val songsByTitle = allSongs.groupBy { it.title.lowercase().trim() }
        val songsByFileName = allSongs.groupBy { it.path.substringAfterLast("/").substringBeforeLast(".") }
        val songsByTitleAndArtist = allSongs.groupBy { "${it.title.lowercase().trim()} - ${it.artist.lowercase().trim()}" }

        val totalSongs = entries.size
        val resolvedIds = mutableListOf<String>()

        for ((index, entry) in entries.withIndex()) {
            if (entry.path.isNotBlank()) {
                val songByPath = songsByPath[entry.path]
                if (songByPath != null) {
                    resolvedIds.add(songByPath.id)
                    onProgress(index + 1, totalSongs, songByPath.title, songByPath.artist)
                    continue
                }
                val fileName = entry.path.substringAfterLast("/").substringBeforeLast(".")
                val matchedSong = songsByFileName[fileName]?.firstOrNull()
                if (matchedSong != null) {
                    resolvedIds.add(matchedSong.id)
                    onProgress(index + 1, totalSongs, matchedSong.title, matchedSong.artist)
                    continue
                }
            }

            if (entry.title.isNotBlank()) {
                val key = "${entry.title.lowercase().trim()} - ${entry.artist.lowercase().trim()}"
                val match = songsByTitleAndArtist[key]?.firstOrNull()
                    ?: songsByTitle[entry.title.lowercase().trim()]?.firstOrNull()
                if (match != null) {
                    resolvedIds.add(match.id)
                    onProgress(index + 1, totalSongs, match.title, match.artist)
                    continue
                }
            }
            onProgress(index + 1, totalSongs, entry.title, entry.artist)
        }

        return Pair(playlistName, resolvedIds.distinct())
    }

    private fun splitCsvRow(row: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < row.length) {
            val c = row[i]
            when {
                c == '"' && !inQuotes -> inQuotes = true
                c == '"' && inQuotes && i + 1 < row.length && row[i + 1] == '"' -> {
                    current.append('"'); i++
                }
                c == '"' && inQuotes -> inQuotes = false
                c == ',' && !inQuotes -> { result.add(current.toString()); current.clear() }
                else -> current.append(c)
            }
            i++
        }
        result.add(current.toString())
        return result
    }
}

private data class M3uEntry(
    val path: String,
    val extTitle: String = "",
    val extArtist: String = "",
    val extDurationMs: Long = 0L
)

private data class CsvEntry(
    val title: String,
    val artist: String,
    val album: String,
    val durationStr: String,
    val path: String
)
