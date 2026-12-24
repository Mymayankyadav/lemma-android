package io.github.mymayankyadav.lemma.browser.journey

import io.github.mymayankyadav.lemma.browser.local.resource.*

/** Bounded, deterministic samples in source order. No original or decoded pixels are persisted. */
internal fun sampleTargets(info: MediaInfo): List<MediaTarget> = when (info.kind) {
    MediaKind.IMAGE -> listOf(MediaTarget.Still)
    MediaKind.PDF, MediaKind.TEXT -> List(minOf(MAX_BATCH, checkNotNull(info.pages))) { MediaTarget.Page(it) }
    MediaKind.VIDEO -> {
        val length = checkNotNull(info.durationMs)
        val count = minOf(MAX_BATCH.toLong(), length).toInt()
        interval(0, length / count, count)
    }
}
