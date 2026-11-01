package com.hyypucs.y2downloader.telegram

/**
 * Telegram message-link recognition — pure URL logic, kept free of
 * Android APIs (and of TDLib itself) so it can be checked off-device.
 *
 * The links the app routes to the Telegram path:
 *   https://t.me/<username>/<message_id>          public channel/group
 *   https://t.me/c/<internal_id>/<message_id>     private supergroup/channel
 *   https://t.me/c/<internal_id>/<thread>/<id>    private, inside a topic/thread
 *   telegram.me / telegram.dog hosts work the same way.
 *
 * Resolving the link to an actual message is TDLib's job
 * (GetMessageLinkInfo); this object only decides "is this ours".
 */
object TelegramLinks {

    private val messageLinkPattern = Regex(
        """(?i)https?://(?:www\.)?(?:t\.me|telegram\.me|telegram\.dog)/""" +
            """(?:c/\d+|\+[A-Za-z0-9_-]+|[A-Za-z][A-Za-z0-9_]{2,})/\d+(?:/\d+)?(?:[?#].*)?$""",
    )

    /** True when [url] is a single-message Telegram link. */
    fun isTelegramMessageUrl(url: String): Boolean =
        messageLinkPattern.matches(url.trim())

    /**
     * The chat id of a private /c/ link, in TDLib form
     * (-100<internal_id>), or null for public links / non-matches.
     * Only a fallback for diagnostics — GetMessageLinkInfo resolves
     * both shapes properly.
     */
    fun privateChatId(url: String): Long? {
        val m = Regex("""(?i)/c/(\d+)/""").find(url.trim()) ?: return null
        return "-100${m.groupValues[1]}".toLongOrNull()
    }
}
