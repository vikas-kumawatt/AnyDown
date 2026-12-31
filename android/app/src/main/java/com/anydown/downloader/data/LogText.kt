package com.anydown.downloader.data

import com.anydown.downloader.domain.Links

/** What went wrong, without the links that were used: a phone's log ends up in bug reports. */
internal fun Throwable.forLog(): String = generateSequence(this) { it.cause }.take(4)
    .joinToString(" < ") { "${it.javaClass.simpleName}: ${Links.shortened(it.message.orEmpty())}" }
