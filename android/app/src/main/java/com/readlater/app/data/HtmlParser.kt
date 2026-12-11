package com.readlater.app.data

import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * A displayable/speakable block of an article. The index of a block in the list
 * returned by [HtmlParser.parse] is the canonical paragraph index used by
 * readParagraph, highlight.paragraphIndex and TTS — the parse is deterministic.
 */
sealed class Block {
    /** [startSec]: where this paragraph starts in the episode audio, for a
     *  podcast transcript (the server's data-t attribute); null otherwise.
     *  [adEndSec]: set when the paragraph is part of an ad break — where the
     *  whole break ends (data-ad-end). [audioSec]: how long the audio those
     *  times were taken from runs (data-dur), so a player holding a different
     *  cut of the episode can tell the times are not its own. */
    data class Paragraph(
        val text: String,
        val startSec: Double? = null,
        val adEndSec: Double? = null,
        val audioSec: Double? = null,
    ) : Block()
    data class Heading(val text: String, val level: Int) : Block()
    data class Quote(val text: String) : Block()
    data class ImageBlock(val src: String, val alt: String?) : Block()
    /** A caption or photo credit belonging to an image: shown quietly, never spoken. */
    data class Caption(val text: String) : Block()
}

/**
 * Finds where in an article a highlight made elsewhere belongs. The web
 * reader saves only the selected text, and a Kindle or photo book counts
 * paragraphs its own way, so the paragraph is found by looking for the text.
 */
object HighlightPlacer {
    private const val WS = "[\\s\\u00A0]+"
    private val wsRegex = Regex(WS)

    private fun textOf(b: Block): String? = when (b) {
        is Block.Paragraph -> b.text
        is Block.Quote -> b.text
        is Block.Caption -> b.text
        is Block.Heading -> b.text
        is Block.ImageBlock -> null
    }

    /** [s] as a pattern that matches it whatever the spacing between words. */
    private fun loose(s: String): Regex? {
        val words = s.trim().split(wsRegex).filter { it.isNotEmpty() }
        if (words.isEmpty()) return null
        return Regex(words.joinToString(WS) { Regex.escape(it) })
    }

    private fun find(blocks: List<Block>, piece: String, hint: Int?): Pair<Int, String>? {
        val order = listOfNotNull(hint?.takeIf { it in blocks.indices }) + blocks.indices
        for (i in order) if (textOf(blocks[i])?.contains(piece) == true) return i to piece
        val pattern = loose(piece) ?: return null
        for (i in order) {
            val m = textOf(blocks[i])?.let { pattern.find(it) } ?: continue
            return i to m.value
        }
        return null
    }

    /**
     * The block [text] sits in, and the text to keep for it: the block's own
     * wording when found (so it can be drawn as an inline span). [hint] is the
     * server's paragraph, tried first and used when the text can't be found;
     * -1 when there is nothing to go on (it is then listed but not drawn).
     */
    fun place(blocks: List<Block>, text: String, hint: Int?): Pair<Int, String> {
        find(blocks, text, hint)?.let { return it }
        // A selection across paragraphs: anchor it where it starts.
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size > 1) find(blocks, lines.first(), hint)?.let { return it.first to text }
        return (hint?.takeIf { it in blocks.indices } ?: -1) to text
    }
}

object HtmlParser {

    private val containerTags = setOf(
        "div", "section", "article", "main", "aside",
        "header", "footer", "nav", "ul", "ol", "figure", "details"
    )

    private val skippedTags = setOf("script", "style", "noscript", "template", "iframe")

    /**
     * Longest block still treated as a caption. Anything longer inside a figure
     * is real prose that happens to sit there, and stays a spoken paragraph.
     * Mirrored in server/tts.js (CAPTION_MAX).
     */
    const val CAPTION_MAX = 500

    /** Longest credit line ("Photograph: Jane Doe / Getty Images"). */
    const val CREDIT_MAX = 200

    /** class names that mark caption/credit wrappers (wp-caption-text, image-credit, figure__caption). */
    private val captionClass = Regex("""(^|[\s_-])(caption|credits?)([\s_-]|$)""", RegexOption.IGNORE_CASE)

    // Both mirrored verbatim in server/tts.js — keep them in step.
    private val creditLead = Regex(
        """^(photo(graph)?s?|image|illustration|artwork|picture|video|map|chart|graphic|credit|source|courtesy)\b\s*(by\b|:|credit\b|courtesy\b|of\b)""",
        RegexOption.IGNORE_CASE
    )
    private val creditTail = Regex(
        """(getty images|reuters|associated press|ap photo|shutterstock|alamy|afp|epa(-efe)?|bloomberg|pa images|nurphoto|redux|contributor)\s*[).]?$""",
        RegexOption.IGNORE_CASE
    )

    private val captionWrapTags = setOf("em", "i", "small", "cite")

    /**
     * Captions only ever change a block's TYPE (Paragraph -> Caption), never how
     * many blocks an element yields, so saved highlight/reading/TTS indices stay
     * valid for articles cached before this rule existed.
     */
    fun parse(html: String): List<Block> {
        val blocks = mutableListOf<Block>()
        val body = Jsoup.parse(html).body()
        walk(body, blocks, inCaption = false)
        return blocks
    }

    private fun isCaptionElement(el: Element): Boolean {
        val tag = el.tagName().lowercase()
        if (tag == "figcaption") return true
        if (tag == "figure") return el.selectFirst("img, picture, video") != null
        return captionClass.containsMatchIn(el.className())
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("""\s+"""), " ").trim().trim('.', ' ')

    /** Is a whole block wrapped in one italic/small element — the usual look of a caption? */
    private fun isWrappedInline(el: Element): Boolean {
        val nodes = el.childNodes().filterNot { it is org.jsoup.nodes.TextNode && it.isBlank }
        val only = nodes.singleOrNull() as? Element ?: return false
        return only.tagName().lowercase() in captionWrapTags
    }

    fun isCredit(text: String): Boolean =
        text.length <= CREDIT_MAX && (creditLead.containsMatchIn(text) || creditTail.containsMatchIn(text))

    /**
     * A text block that directly follows an image, outside any figure (a flattened
     * extraction). Only claimed as a caption on positive evidence — a paragraph
     * after a picture is usually still the article.
     */
    private fun isLooseCaption(el: Element, text: String, prev: Block?): Boolean {
        if (text.length > CAPTION_MAX) return false
        return when (prev) {
            is Block.ImageBlock -> {
                val alt = prev.alt?.let(::norm).orEmpty()
                val t = norm(text)
                (alt.length >= 12 && t.length >= 12 && (t.contains(alt) || alt.contains(t))) ||
                    isCredit(text) ||
                    (text.length <= 300 && isWrappedInline(el))
            }
            // caption, then its credit on the next line
            is Block.Caption -> isCredit(text)
            else -> false
        }
    }

    private fun addText(blocks: MutableList<Block>, el: Element, text: String, inCaption: Boolean) {
        val caption = (inCaption && text.length <= CAPTION_MAX) || isLooseCaption(el, text, blocks.lastOrNull())
        blocks.add(
            if (caption) Block.Caption(text)
            else Block.Paragraph(
                text,
                el.attr("data-t").toDoubleOrNull()?.takeIf { it >= 0 },
                el.attr("data-ad-end").toDoubleOrNull()?.takeIf { it >= 0 },
                el.attr("data-dur").toDoubleOrNull()?.takeIf { it > 0 },
            )
        )
    }

    private fun walk(element: Element, blocks: MutableList<Block>, inCaption: Boolean) {
        for (child in element.children()) {
            val tag = child.tagName().lowercase()
            val caption = inCaption || isCaptionElement(child)
            when {
                tag.length == 2 && tag[0] == 'h' && tag[1] in '1'..'6' -> {
                    val text = child.text().trim()
                    if (text.isNotEmpty()) blocks.add(Block.Heading(text, tag[1] - '0'))
                }

                tag == "blockquote" -> {
                    val text = child.text().trim()
                    if (text.isNotEmpty()) blocks.add(Block.Quote(text))
                }

                tag == "img" -> {
                    val src = child.attr("src").trim()
                    if (src.isNotEmpty()) {
                        blocks.add(Block.ImageBlock(src, child.attr("alt").trim().ifEmpty { null }))
                    }
                }

                tag == "p" || tag == "li" || tag == "pre" -> {
                    val text = child.text().trim()
                    if (text.isNotEmpty()) {
                        addText(blocks, child, text, caption)
                    } else {
                        // e.g. a <p> that only wraps an <img>
                        walk(child, blocks, caption)
                    }
                }

                tag in containerTags -> walk(child, blocks, caption)

                tag in skippedTags -> Unit

                else -> {
                    // Any other text-bearing block (figcaption, tables, dl, custom tags, ...)
                    val text = child.text().trim()
                    if (text.isNotEmpty()) addText(blocks, child, text, caption)
                }
            }
        }
    }
}
