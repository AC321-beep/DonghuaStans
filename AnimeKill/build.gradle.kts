// use an integer for version numbers
version = 1

cloudstream {
    description = "Watch Chinese Anime (Donghua) and Short Drama online free with English subtitles on AnimeKill."
    authors = listOf("AC321-beep")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     */
    status = 1

    tvTypes = listOf(
        "Anime",
        "AnimeMovie",
    )

    language = "zh"

    iconUrl = "https://www.google.com/s2/favicons?domain=animekill.com&sz=256"
}
