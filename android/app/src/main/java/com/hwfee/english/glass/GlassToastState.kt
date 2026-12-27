package com.hwfee.english.glass

import androidx.compose.runtime.mutableStateOf

data class ToastSnapshot(
    val visible: Boolean = false,
    val message: String = "",
    val detail: String = "",
    val kind: String = "info",
    val hasUndo: Boolean = false,
    val seq: Int = 0,
)

object GlassToastState {
    val state = mutableStateOf(ToastSnapshot())
    fun reset() { state.value = ToastSnapshot() }
}
