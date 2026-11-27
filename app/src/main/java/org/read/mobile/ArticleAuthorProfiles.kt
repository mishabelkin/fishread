package org.read.mobile

import org.jsoup.nodes.Document

private val profileMarker = Regex(
    """(?:^|\s)(?:author[-_]?(?:bio(?:graphy)?|profile(?:[-_]?card)?)|about[-_]?(?:the[-_]?)?authors?)(?:[-_](?:section|container|wrapper|\d+))?(?=\s|$)""",
    RegexOption.IGNORE_CASE
)

internal fun marksAuthorProfile(value: String) = value.isNotEmpty() && profileMarker.containsMatchIn(value)

internal fun removeAuthorProfileCards(document: Document) {
    // Remove the component, not links to authors: inline names are article text.
    document.select("aside, section, div, address, footer").forEach { el ->
        if ((marksAuthorProfile(el.id()) || marksAuthorProfile(el.className()) || marksAuthorProfile(el.attr("data-testid"))) &&
            el.selectFirst("article, main, [itemprop=articleBody]") == null) el.remove()
    }
}

private const val NAME_PART = """(?:\p{Lu}[\p{L}\p{M}'\u2019.-]*|de|van|von|der|da)"""
private const val NAME = """\p{Lu}[\p{L}\p{M}'\u2019.-]*(?:\s+$NAME_PART){1,5}"""
private val delimitedByline = Regex("""$NAME(?:\s*[,;]\s*(?:and\s+)?$NAME)+""")
internal fun isDelimitedAuthorByline(text: String): Boolean = delimitedByline.matches(text)
private val beforeUpdate = Regex("""^,?\s*(?i:(?:author )?page for)\s+$NAME\s+Updated\b\s*""")
private val onlyProfile = Regex("""^(?:,\s*(?i:(?:author )?page for)|(?i:author page for))\s+$NAME,?$""")
private val repeatedName = Regex("""\bAuthor page for\s+($NAME)\s+\1(?=\s|[,;]|$)""")
private val updateDate = Regex("""^(?:\d|(?i:Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|Jun(?:e)?|Jul(?:y)?|Aug(?:ust)?|Sept?(?:ember)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)\.?\s+\d)""")

internal fun stripAuthorProfileLabel(text: String, wsj: Boolean): String {
    if (!text.contains("page for ", ignoreCase = true)) return text
    if (!wsj && !text.startsWith(',') && !text.startsWith("Author page for ", true)) return text
    // "Updated" delimits the link even when Chrome fuses it to the lede.
    beforeUpdate.find(text)?.let { match ->
        val rest = text.substring(match.range.last + 1)
        return if (updateDate.containsMatchIn(rest)) "Updated $rest" else rest
    }
    if (onlyProfile.matches(text)) return ""
    // The accessible link name is sometimes spoken twice. Match the repeat
    // instead of consuming an arbitrary number of capitalized words after it.
    return repeatedName.replace(text, "").trim()
}
