package com.hwfee.english.glass

import androidx.compose.runtime.mutableStateOf

data class MiniPlayerSnapshot(
    val visible: Boolean = false,
    val title: String = "",
    val subtitle: String = "",
    val playing: Boolean = false,
    val progress: Float = 0f,
    val coverLetter: String = "E",
    val artworkPath: String = "",
)

/** Compose-side mirror of the mini-player state pushed from web/shell.js via TabBar.setMiniPlayer. */
object GlassMiniPlayerState {
    val state = mutableStateOf(MiniPlayerSnapshot())
    fun reset() { state.value = MiniPlayerSnapshot() }
}
