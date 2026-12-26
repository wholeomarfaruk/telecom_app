package software.toolshub.telecomserverapp.ussd

/**
 * Reads an operator's offer list. Same rules as the server's App\Support\UssdMenu
 * (offers, nextKey): it sends the picked offer's text as it read it there, and this
 * must read the same text again. Change both together.
 */
object UssdOffers {
    private const val NEXT = "(?:next|more|পরবর্তী|পরের|আরও|আরো)(?:\\s+(?:pages?|offers?|list|পেজ|পাতা|অফার))?"
    private const val VERB = "(?:reply|press|type|enter|send|dial)"

    // "* Next", "99. More", "Press # for next"
    private val KEY_FIRST = Regex("^(?:$VERB\\s+)?([*#]|\\d{1,2})\\s*[.):=>-]*\\s*(?:(?:for|to\\s+see)\\s+)?$NEXT[\\s.:)>-]*$", RegexOption.IGNORE_CASE)

    // "Next Page *", "Next: #", "For more offers press 9"
    private val KEY_LAST = Regex("^(?:(?:for|to\\s+see)\\s+)?$NEXT\\s*[=:(>-]*\\s*(?:$VERB\\s+)?([*#]|\\d{1,2})[\\s.)]*$", RegexOption.IGNORE_CASE)

    private val OPTION = Regex("^(\\d{1,2})\\s*[.):-]\\s*(\\S.*)$")
    private val CLOCK = Regex("^\\d{1,2}:\\d{2}(?!\\d)")
    private val MENU = Regex("^(?:back|prev(?:ious)?|main\\s*menu|exit|cancel|log\\s*out|পূর্ববর্তী|আগের)(?!\\p{L})[^0-9]{0,20}(?:\\d\\s*\\.?\\s*log\\s*out)?$", RegexOption.IGNORE_CASE)
    private val FOOTER = Regex("^(?:reply|enter|type|select|choose|press|input|send|dial|please)(?!\\p{L})", RegexOption.IGNORE_CASE)
    private val SPACES = Regex("\\s+")

    private fun lines(screen: String): List<String> =
        screen.lines().map { it.replace(SPACES, " ").trim() }.filter { it.isNotEmpty() }

    private fun lineKey(line: String): String? =
        (KEY_FIRST.find(line) ?: KEY_LAST.find(line))?.groupValues?.get(1)

    /** What to type for the next page, as the screen says; null = it says nothing. */
    fun nextKey(screen: String): String? = lines(screen).firstNotNullOfOrNull { lineKey(it) }

    /** number → text on one line; an offer written over two lines is one. */
    fun offers(screen: String): Map<String, String> {
        val found = LinkedHashMap<String, String>()
        var current: String? = null
        var last = -1
        for (line in lines(screen)) {
            if (lineKey(line) != null) {
                current = null
                continue
            }
            val option = OPTION.find(line)
            val number = option?.groupValues?.get(1)
            val open = current
            val text = option?.groupValues?.get(2).orEmpty()
            if (option != null && MENU.containsMatchIn(text)) {
                current = null
            } else if (number != null && number.toInt() > last && !CLOCK.containsMatchIn(line)) {
                // A smaller number is not a new option: "1.5GB" on the second line of offer 3.
                last = number.toInt()
                current = number
                found[number] = text
            } else if (FOOTER.containsMatchIn(line)) {
                current = null
            } else if (open != null) {
                found[open] = found[open].orEmpty() + " " + line
            }
        }
        return found
    }

    /** The number of the offer with exactly this text ([before] = its number when it was picked, preferred). */
    fun find(screen: String, text: String, before: String): String? {
        val wanted = text.replace(SPACES, " ").trim().lowercase()
        val same = offers(screen).filterValues { it.lowercase() == wanted }.keys
        return if (before in same) before else same.firstOrNull()
    }
}
