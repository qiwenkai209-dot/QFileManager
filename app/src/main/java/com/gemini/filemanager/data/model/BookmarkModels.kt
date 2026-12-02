package com.gemini.filemanager.data.model

import kotlinx.serialization.Serializable

@Serializable
data class BookmarkItem(
    val id: String,
    val title: String,
    val url: String,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

