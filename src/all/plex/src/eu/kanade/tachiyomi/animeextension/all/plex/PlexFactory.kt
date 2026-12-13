package eu.kanade.tachiyomi.animeextension.all.plex

import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.AnimeSourceFactory

class PlexFactory : AnimeSourceFactory {
    override fun createSources(): List<AnimeSource> {
        val firstPlex = Plex("1")
        val extraCount = firstPlex.preferences
            .getString(Plex.EXTRA_SOURCES_COUNT_KEY, Plex.EXTRA_SOURCES_COUNT_DEFAULT)!!
            .toIntOrNull() ?: 1

        return buildList(extraCount) {
            add(firstPlex)
            for (i in 2..extraCount) {
                add(Plex("$i"))
            }
        }
    }
}
