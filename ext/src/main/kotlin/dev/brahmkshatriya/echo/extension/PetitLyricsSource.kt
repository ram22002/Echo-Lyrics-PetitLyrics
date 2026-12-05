package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.settings.Setting
import dev.brahmkshatriya.echo.common.settings.SettingSlider
import dev.brahmkshatriya.echo.common.settings.SettingTextInput
import dev.brahmkshatriya.echo.common.settings.Settings

/**
 * PetitLyrics XML API (`p0.petitlyrics.com`). Defaults to the Android SDK `clientAppId`
 * (`p1110417`, `terminalType=10`) when no custom id is configured, and decodes base64
 * `<lyricsData>` (`<wsy>` word-synced XML, LRC, or plain text).
 */
internal class PetitLyricsSource : LyricsSource {

    private val throttle = Throttle(500)

    override suspend fun search(track: Track, settings: Settings?): List<Lyrics> {
        val appId = appId(settings)
        val query = track.query()
        if (query.title.isBlank() || query.artist.isBlank()) return emptyList()
        throttle.await()
        val type = lyricsType(settings)
        val form = "clientAppId=" + Http.encode(appId) +
            "&terminalType=$TERMINAL_TYPE&lyricsType=$type" +
            "&key_title=" + Http.encode(track.title) +
            "&key_artist=" + Http.encode(query.artist)
        val xml = Http.postForm(API_URL, form)
        if (tag(xml, "status") != "00000000") return emptyList()

        val songs = SONG_RE.findAll(xml).mapNotNull { match ->
            val block = match.groupValues[1]
            val lyricsData = tag(block, "lyricsData")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = decodeEntities(tag(block, "title").orEmpty().ifBlank { track.title })
            val artist = decodeEntities(tag(block, "artist").orEmpty().ifBlank { query.artist })
            val album = decodeEntities(tag(block, "album").orEmpty())
            val id = tag(block, "lyricsId")?.takeIf { it.isNotBlank() } ?: candidateId(title, artist)
            Triple(id, Candidate(title, artist, album, 0L), lyricsData)
        }.toList()

        return songs.filter { Match.accept(query, it.second) }
            .sortedByDescending { Match.score(query, it.second) }
            .take(5)
            .map { (id, candidate, data) ->
                Lyrics(
                    id = "petitlyrics:$id",
                    title = candidate.title,
                    subtitle = candidate.artist + " • PetitLyrics",
                    lyrics = null,
                    extras = mapOf("data" to data),
                )
            }
    }

    override suspend fun load(lyrics: Lyrics, settings: Settings?): Lyrics {
        val rawBase64 = lyrics.extras["data"]?.takeIf { it.isNotBlank() }
            ?: throw LyricsException("PetitLyrics candidate is missing its lyrics payload")
        val decoded = Codec.base64(rawBase64).toString(Charsets.UTF_8)
        if (decoded.contains("<wsy", ignoreCase = true)) {
            val lines = parseWsy(decoded)
            if (lines.isNotEmpty()) return lyrics.copy(lyrics = timed(lines, lines.any { it.words.size > 1 }))
        }
        val lrcLines = Lrc.parse(decoded)
        if (lrcLines.isNotEmpty()) return lyrics.copy(lyrics = timed(lrcLines, lrcLines.any { it.words.size > 1 }))
        val plainLines = Lrc.parsePlain(decoded)
        if (plainLines.isNotEmpty()) return lyrics.copy(lyrics = plain(plainLines.joinToString("\n")))
        throw LyricsException("PetitLyrics payload could not be parsed")
    }

    private fun parseWsy(xml: String): List<Line> {
        val lines = mutableListOf<Line>()
        for (lineMatch in LINE_RE.findAll(xml)) {
            val block = lineMatch.groupValues[1]
            val lineText = decodeEntities(tag(block, "linestring").orEmpty())
            val words = WORD_RE.findAll(block).mapNotNull { wm ->
                val wb = wm.groupValues[1]
                val start = tag(wb, "starttime")?.toLongOrNull() ?: return@mapNotNull null
                val end = tag(wb, "endtime")?.toLongOrNull() ?: start
                val wordText = decodeEntities(tag(wb, "wordstring").orEmpty())
                if (wordText.isEmpty()) null else Word(start, maxOf(start, end), wordText)
            }.toList()
            if (words.isNotEmpty()) {
                val start = words.first().startMs
                val end = words.last().endMs
                val text = lineText.ifBlank { words.joinToString("") { it.text } }
                if (text.isNotBlank()) lines += Line(start, maxOf(start, end), text, words)
            }
        }
        return lines.sortedBy { it.startMs }
    }

    private fun appId(settings: Settings?): String =
        settings?.getString(KEY_APP_ID)?.trim().orEmpty().ifEmpty { DEFAULT_APP_ID }

    private fun lyricsType(settings: Settings?): Int =
        (settings?.getInt(KEY_TYPE) ?: 3).coerceIn(1, 3)

    private fun tag(xml: String, name: String): String? {
        val cdata = Regex("<$name>\\s*<!\\[CDATA\\[(.*?)]]>\\s*</$name>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        cdata.find(xml)?.let { return it.groupValues[1] }
        val plain = Regex("<$name>(.*?)</$name>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        return plain.find(xml)?.groupValues?.get(1)?.trim()
    }

    companion object {
        const val KEY_APP_ID = "client_app_id"
        const val KEY_TYPE = "lyrics_type"
        private const val API_URL = "https://p0.petitlyrics.com/api/GetPetitLyricsData.php"
        private const val DEFAULT_APP_ID = "p1110417"
        private const val TERMINAL_TYPE = "10"
        private val SONG_RE = Regex("<song>(.*?)</song>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        private val LINE_RE = Regex("<line>(.*?)</line>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        private val WORD_RE = Regex("<word>(.*?)</word>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

        fun settings(): List<Setting> = listOf(
            SettingTextInput(
                title = "Client App ID",
                key = KEY_APP_ID,
                summary = "Optional. Leave blank to use the default Android SDK id.",
                defaultValue = "",
            ),
            SettingSlider(
                title = "Lyrics type",
                key = KEY_TYPE,
                summary = "1 = plain, 2 = line synced, 3 = word synced.",
                defaultValue = 3,
                from = 1,
                to = 3,
                steps = 2,
            ),
        )
    }
}
