package eu.kanade.tachiyomi.data.download.anime

internal fun hasCompleteAnimeDuration(expected: Float, actual: Float?): Boolean =
    expected.isFinite() && expected > 0f &&
        actual != null && actual.isFinite() && actual > 0f &&
        actual >= expected - minOf(1f, expected * 0.02f)
