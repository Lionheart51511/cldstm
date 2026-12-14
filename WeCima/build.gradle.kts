// wecima_abdo — CloudStream extension for WeCima (personal/educational use)
// NOTE: https://weciema.net 301-redirects via wecima.meme to weciema.name,
// which answers every non-browser request with a Cloudflare interactive
// challenge (403, Cf-Mitigated: challenge, verified 2026-12-15). The live
// WeCima mirror https://wecima.beauty is therefore the working mainUrl;
// see Utils.normalizeUrl, which maps the gated hosts onto it.

version = 1

cloudstream {
    description = "wecima_abdo provider for CloudStream (WeCima — wecima.beauty mirror; weciema.net is Cloudflare-challenge gated). Qualities limited to 360/480/720 with a marked fallback when only higher renditions exist."
    authors = listOf("wecima_abdo")
    status = 3
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    language = "ar"
    requiresResources = false
}
