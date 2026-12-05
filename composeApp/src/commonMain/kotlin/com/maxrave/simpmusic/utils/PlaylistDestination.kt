package com.maxrave.simpmusic.utils

internal const val LAST_PLAYLIST_DESTINATION = "last_playlist_destination"

internal fun playlistDestinationKey(id: Long): String = "local:$id"

internal fun playlistDestinationKey(browseId: String): String = "youtube:${browseId.removePrefix("VL")}"
