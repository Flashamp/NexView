package dev.azeez.nexview

import android.net.Uri

enum class MediaKind {
    VIDEO,
    AUDIO,
    PHOTO
}

data class MediaItemInfo(
    val uri: Uri,
    val kind: MediaKind,
    val title: String
)
