package app.telegramedia.player

/** A preferred subtitle language: [codes] are the tags mpv matches against a track's language. */
data class SubtitleLanguage(val id: String, val label: String, val codes: String)

object SubtitleLanguages {
    val all = listOf(
        // No preference: mpv only turns on a track the file marks as default.
        SubtitleLanguage("none", "File default", ""),
        SubtitleLanguage("fr", "French", "fr,fre,fra"),
        SubtitleLanguage("en", "English", "en,eng"),
        SubtitleLanguage("es", "Spanish", "es,spa"),
        SubtitleLanguage("de", "German", "de,ger,deu"),
        SubtitleLanguage("it", "Italian", "it,ita"),
        SubtitleLanguage("pt", "Portuguese", "pt,por"),
    )

    fun byId(id: String): SubtitleLanguage = all.firstOrNull { it.id == id } ?: all.first()
}
