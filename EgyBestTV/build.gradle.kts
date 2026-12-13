// Integer version: bump this on every release so CloudStream offers the update.
version = 3

cloudstream {
    description = "egybesttv_abdo provider for CloudStream (egybesttv.net)"
    authors = listOf("egybesttv_abdo")

    // 0 = Down, 1 = Ok, 2 = Slow, 3 = Beta-only.
    // Beta-only until playback is verified on a real device.
    status = 3

    // Must match supportedTypes in EgyBestTVProvider (all are TvType values).
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    language = "ar"
    requiresResources = false
}
