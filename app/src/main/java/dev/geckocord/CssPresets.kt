package dev.geckocord

/** Built-in CSS presets layered independently from the user's custom CSS. */
object CssPresets {
    const val AMOLED_BLACK = """
        .theme-dark, html[data-gc-mobile] {
          --background-primary: #000000 !important;
          --background-secondary: #060606 !important;
          --background-secondary-alt: #000000 !important;
          --background-tertiary: #000000 !important;
          --background-base-lowest: #000000 !important;
          --background-base-lower: #050505 !important;
          --background-base-low: #080808 !important;
          --chat-background-default: #000000 !important;
          --channeltextarea-background: #0d0d0d !important;
        }
        html[data-gc-mobile] #gc-tabs {
          background: #000000 !important;
          border-top-color: #161616 !important;
        }
    """

    const val HIDE_UPSELLS = """
        a[href="/store"],
        a[href="/shop"],
        a[href="/quest-home"],
        [class*="channelTextArea_"] [class*="buttons_"] > :has([aria-label*="gift" i]),
        [class*="channelTextArea_"] [class*="buttons_"] > :has([aria-label*="nitro" i]),
        [class*="premiumBanner_"],
        [class*="upsellContainer_"] {
          display: none !important;
        }
    """

    const val COMPACT_CHAT = """
        [class*="messageListItem_"] [class*="cozy_"] {
          padding-top: 1px !important;
          padding-bottom: 1px !important;
        }
        [class*="groupStart_"] {
          margin-top: 0.45rem !important;
        }
        [class*="messageContent_"] {
          line-height: 1.25rem !important;
        }
    """

    fun build(prefs: Prefs): String = buildString {
        if (prefs.presetAmoled) append(AMOLED_BLACK).append('\n')
        if (prefs.presetHideUpsells) append(HIDE_UPSELLS).append('\n')
        if (prefs.presetCompactChat) append(COMPACT_CHAT).append('\n')
    }.trim()
}
