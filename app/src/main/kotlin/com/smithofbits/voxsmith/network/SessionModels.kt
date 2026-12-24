package com.smithofbits.voxsmith.network

data class SessionPage(val items: List<Session>, val next: String?)

data class Session(
    val id: String,
    val title: String,
    val directory: String,
    val projectId: String,
)
