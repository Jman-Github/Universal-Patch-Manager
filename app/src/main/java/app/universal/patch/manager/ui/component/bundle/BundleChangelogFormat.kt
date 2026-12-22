package app.universal.patch.manager.ui.component.bundle

private val listItemMarkerRegex =
    Regex("""(?:[-+*]|\d+[.)])(?=\s|$)""")

private val changelogAtxPrefix = Regex("""^#{1,6}(?:[ \t]+|$)""")
private val paragraphBreakRegex = Regex("""^(?:>|=+\s*$)""")

// A thematic break takes precedence over a list marker, even inside a
// marker chain. Find its suffix once instead of checking every remaining tail.
private fun String.thematicBreakStart(): Int {
    var start = indexOfLast { it != ' ' && it != '\t' }
    if (start < 2) return -1
    val marker = this[start]
    if (marker != '*' && marker != '-' && marker != '_') return -1
    var count = 1
    for (i in start - 1 downTo 0) {
        when (this[i]) {
            marker -> {
                start = i
                count++
            }
            ' ', '\t' -> continue
            else -> break
        }
    }
    return if (count >= 3) start else -1
}

private fun String.isParagraphBreak(): Boolean =
    thematicBreakStart() == 0 || changelogAtxPrefix.containsMatchIn(this) || paragraphBreakRegex.containsMatchIn(this)

private fun Int.atCodeIndent(base: Int): Boolean = this - base >= CODE_BLOCK_INDENT_WIDTH

// In an open paragraph, a short dash line can underline the text without
// being a thematic break. At code indentation even a lone dash is literal.
private fun String.isShortDashLine(): Boolean =
    startsWith('-') && trimEnd(' ', '\t').let { it == "-" || it == "--" }

private fun String.isShortSetextUnderline(indent: Int, base: Int): Boolean =
    indent - base in 0 until CODE_BLOCK_INDENT_WIDTH && isShortDashLine()

private fun String.continuesParagraph(indent: Int, base: Int): Boolean = when {
    isBlank() || isShortSetextUnderline(indent, base) -> false
    indent.atCodeIndent(base) -> !startsWithListItemMarker() || isShortDashLine()
    else -> !isParagraphBreak() && !listItemMarkerRegex.matchesAt(this, 0) && openingFenceLength() == 0
}

internal fun String.continuesChangelogParagraph(base: Int): Boolean =
    trimStart(' ', '\t').continuesParagraph(leadingIndentWidth(), base)

// Record list padding inside each quote, including alternating quote/list
// containers. A missing prefix or dedent ends the fence without a closer.
// Keep ancestor columns without copying the list stack on each line. Identity
// distinguishes a continuing paragraph from a sibling with the same padding.
internal class QuoteIndent(val width: Int, val parent: QuoteIndent? = null)

internal class QuotedOpening(val prefix: String, val base: Int, val quote: QuotedBody)

internal class QuotedBody(
    val padding: List<QuoteIndent>,
    val body: String,
    val indentedCode: Boolean = false,
    val marker: QuoteIndent? = null,
)

// Deep indentation makes block markers literal only inside the same open
// paragraph. A blank line or a new quote/list container starts fresh.
private fun QuotedBody.isParagraph(previous: List<QuoteIndent>?): Boolean =
    if (indentedCode) padding == previous && body.isNotBlank() else body.continuesParagraph(0, 0)

private fun String.quotePrefix(
    required: List<QuoteIndent>? = null, previous: List<QuoteIndent>? = null, startColumn: Int = 0,
): QuotedBody? {
    val padding = if (required == null) mutableListOf<QuoteIndent>() else null
    var i = 0
    var depth = 0
    var column = startColumn
    var continuing = previous != null
    var opened: QuoteIndent? = null
    while (required == null || depth < required.size) {
        if (getOrNull(i) != '>') {
            if (required != null) return null
            break
        }
        i++
        column++
        // A quote consumes at most one column after '>', even for a tab.
        val start = column + if (getOrNull(i) == ' ' || getOrNull(i) == '\t') 1 else 0
        while (getOrNull(i) == ' ' || getOrNull(i) == '\t') column = column.afterChar(this[i++])
        val indent = column - start
        if (required != null) {
            val extra = indent - required[depth].width
            if (extra < 0 && i < length) return null
            if (extra >= CODE_BLOCK_INDENT_WIDTH) {
                if (depth != required.lastIndex) return null
                return QuotedBody(required, " ".repeat(extra) + substring(i), indentedCode = true)
            }
        } else {
            // Keep list padding through blank quote lines, until a dedent or a
            // sibling marker replaces the item. Code starts relative to that list.
            var base = (if (continuing) previous?.getOrNull(depth) else null) ?: QuoteIndent(0)
            while (indent < base.width && i < length) {
                continuing = false
                base = base.parent ?: break
            }
            if (indent.atCodeIndent(base.width)) {
                padding?.add(base)
                val body = " ".repeat(indent - base.width) + substring(i)
                return QuotedBody(padding.orEmpty(), body, indentedCode = true, marker = opened)
            }
            while (true) {
                val marker = listItemMarkerRegex.matchAt(this, i) ?: break
                continuing = false
                column += marker.value.length
                i = marker.range.last + 1
                val gap = column
                while (getOrNull(i) == ' ' || getOrNull(i) == '\t') column = column.afterChar(this[i++])
                if (column - gap > CODE_BLOCK_INDENT_WIDTH && i < length) {
                    opened = QuoteIndent(gap + 1 - start, base)
                    padding?.add(opened)
                    return QuotedBody(padding.orEmpty(), "", indentedCode = true, marker = opened)
                }
                base = QuoteIndent((if (i == length) gap + 1 else column) - start, base)
                opened = base
            }
            padding?.add(base)
        }
        depth++
    }
    return QuotedBody(required ?: padding.orEmpty(), substring(i), marker = opened)
}

// All block decisions use the preceding visible line's quote containers.
// A new outer item starts a fresh quote, even at the same column.
private fun String.quotedBody(indent: Int, markerEnd: Int, previous: List<QuoteIndent>?): QuotedBody? {
    if (getOrNull(markerEnd) != '>') return null
    var column = indent
    for (i in 0 until markerEnd) column = column.afterChar(this[i])
    return drop(markerEnd).quotePrefix(previous = previous.takeIf { markerEnd == 0 }, startColumn = column)
}

// Use the same containers for inline evidence and block scanning. Strip quote
// prefixes only in the matching copy, with one newline per original wrap.
internal fun String.changelogMarkerText(
    quote: QuotedBody?, offset: Int, base: Int, nextLine: () -> String?,
): String? {
    if (quote?.indentedCode == true) return null
    val body = quote?.body ?: drop(offset)
    // Recognize headings before flattening links. Hashes in a label are literal.
    if (!body.continuesParagraph(0, 0)) return body.replaceFirst(changelogAtxPrefix, "")
    if ('[' !in body && '`' !in body && !body.startsWith("**")) return body
    return buildString {
        append(body)
        while (true) {
            val line = nextLine() ?: break
            val width = line.leadingIndentWidth()
            val wrap = line.paragraphWrap(width, base, quote) ?: break
            append('\n').append(wrap)
        }
    }
}

// Only an enclosing list item can carry a quote through an omitted prefix.
// At code indentation even a leading '>' is literal paragraph text.
private fun String.isLazyQuoteWrap(indent: Int, base: Int): Boolean =
    base > 0 && indent >= base && continuesParagraph(indent, base)

private inline fun String.paragraphWrap(
    width: Int, base: Int, quote: QuotedBody?, onPrefix: (Int) -> Unit = {},
): String? {
    val trimmed = trimStart(' ', '\t')
    if (quote == null) return takeIf { trimmed.continuesParagraph(width, base) }
    if (trimmed.isLazyQuoteWrap(width, base)) return this
    val body = trimmed.quotedWrap(width, base, quote) ?: return null
    onPrefix(quote.padding.size)
    return body
}

private fun String.quotedWrap(width: Int, base: Int, quote: QuotedBody): String? {
    if (width - base !in 0 until CODE_BLOCK_INDENT_WIDTH) return null
    val wrap = quotePrefix(quote.padding, startColumn = width) ?: return null
    return wrap.body.takeIf { wrap.isParagraph(quote.padding) }
}

private fun String.openingFenceLength(): Int {
    val marker = firstOrNull()
    if (marker != '`' && marker != '~') return 0
    val length = takeWhile { it == marker }.length
    if (length < 3 || (marker == '`' && '`' in drop(length))) return 0
    return length
}

// Index equal-width backtick runs once. An unmatched run is literal and must
// not consume later brackets or trigger another scan of the whole paragraph.
internal fun String.codeSpanEnds(): IntArray {
    val next = mutableMapOf<Int, Int>()
    val ends = IntArray(length) // Zero means no matching closer.
    var i = length
    while (i > 0) {
        val end = i
        if (this[--i] != '`') continue
        while (i > 0 && this[i - 1] == '`') i--
        val width = end - i
        // Prose scanners skip escaped pairs, so an odd backslash count can
        // leave a shorter opener. Inside code the whole run closes the span.
        if (width > 1 && i > 0 && this[i - 1] == '\\') {
            next[width - 1]?.let { ends[i + 1] = it }
        }
        next.put(width, end)?.let { ends[i] = it }
    }
    return ends
}

// Removing a comment or link delimiter must not join two backtick runs.
internal fun StringBuilder.separateCodeRuns(next: Char?) {
    if (next == '`' && lastOrNull() == '`') append(' ')
}

// Strip comments before interpreting list markers, fences or disclosure tags.
// In particular, a fence inside a comment must not hide the next visible item.
internal fun String.withoutChangelogComments(): String {
    if ("<!--" !in this) return this
    // Use the same one-character line breaks as scanChangelogProse, including
    // for offsets past fenced lines that never reach the comment scanner.
    val text = if ('\r' in this) lines().joinToString("\n") else this
    val spans = if ('`' in text) text.codeSpanEnds() else null
    val targets = if ("](" in text) ChangelogLinkTargets(text) else null
    var labelDepth = 0
    var paragraphEnd = -1
    var literalEnd = 0
    var inComment = false
    fun opensFence(
        line: String, items: ArrayDeque<ChangelogItem>, afterBlank: Boolean, previous: List<QuoteIndent>?,
    ): Boolean {
        if (line.openingFenceLength() > 0) return true
        val indent = line.leadingIndentWidth()
        val trimmed = line.trimStart(' ', '\t')
        val offset = trimmed.scanChangelogMarkers(indent) { _, _ -> }
        val fence = trimmed.quotedBody(indent, offset, previous)?.body ?: trimmed.drop(offset)
        if (fence.openingFenceLength() == 0) return false
        if (indent < CODE_BLOCK_INDENT_WIDTH) return true
        val base = items.lastOrNull { it.ownsLine(indent, offset > 0, afterBlank) }?.content ?: 0
        return !indent.atCodeIndent(base)
    }

    fun clean(
        line: String, offset: Int, items: ArrayDeque<ChangelogItem>, afterBlank: Boolean, previous: List<QuoteIndent>?,
    ): String {
        val lineEnd = offset + line.length
        if (paragraphEnd < offset) labelDepth = 0
        // Inspect quote-local blocks even on plain lines. An indented line can
        // continue prose, but cannot start code until that paragraph ends.
        if (!inComment && paragraphEnd < offset && '>' in line) {
            val trimmed = line.trimStart(' ', '\t')
            val indent = line.leadingIndentWidth()
            val markerEnd = trimmed.scanChangelogMarkers(indent) { _, _ -> }
            // A deep wrap keeps its literal '>'. A list marker can still open a new quote.
            val quote = if (markerEnd == 0 && indent.atCodeIndent(items.lastOrNull()?.content ?: 0)) null
                else trimmed.quotedBody(indent, markerEnd, previous)
            if (quote?.indentedCode == true) return line
            if (quote != null) paragraphEnd = text.changelogParagraphEnd(line, lineEnd, items, quote, targets)
        }
        if (literalEnd >= lineEnd) return line
        if (!inComment && "<!--" !in line && '`' !in line &&
            (targets == null || ('[' !in line && labelDepth == 0))
        ) return line
        val visible = StringBuilder()
        var i = maxOf(0, literalEnd - offset)
        var start = 0
        var checkedFence = false
        while (i < line.length) {
            when {
                inComment -> {
                    val end = line.indexOf("-->", i)
                    if (end < 0) return visible.toString()
                    inComment = false
                    i = end + 3
                    start = i
                    visible.separateCodeRuns(line.getOrNull(i))
                    // Keep words apart without inserting padding before a scope.
                    if (visible.lastOrNull()?.isLetterOrDigit() == true && line.getOrNull(i)?.isLetterOrDigit() == true) {
                        visible.append(' ')
                    }
                }
                line[i] == '\\' -> i += 2
                // Labels are prose. Only a complete target in this paragraph
                // shields its title and destination from comment and code syntax.
                targets != null && line[i] == '[' -> {
                    if (paragraphEnd < offset) paragraphEnd = text.changelogParagraphEnd(line, lineEnd, items)
                    labelDepth++
                    i++
                }
                targets != null && labelDepth > 0 && line[i] == ']' -> {
                    labelDepth--
                    i++
                    if (line.getOrNull(i) != '(') continue
                    val close = targets.closingParen(offset + i + 1) ?: continue
                    if (close >= paragraphEnd) continue
                    literalEnd = close + 1
                    i = literalEnd - offset
                }
                // Only the first visible run can open a fence. Check the line after
                // any leading comments, before reading the info string as prose.
                !checkedFence && (line[i] == '~' || line[i] == '`') -> {
                    checkedFence = true
                    if (line.getOrNull(i + 1) != line[i] || line.getOrNull(i + 2) != line[i]) continue
                    // Avoid parsing list markers again for runs in ordinary prose.
                    if (start == 0 && (0 until i).any { line[it].isLetter() }) continue
                    val candidate = if (start == 0) line else visible.toString() + line.substring(start)
                    if (opensFence(candidate, items, afterBlank, previous)) return candidate
                }
                line[i] == '`' -> {
                    val end = spans?.get(offset + i)?.takeIf { it != 0 }
                    if (end != null && end > lineEnd && paragraphEnd < offset) {
                        paragraphEnd = text.changelogParagraphEnd(line, lineEnd, items)
                    }
                    if (end != null && end <= maxOf(lineEnd, paragraphEnd)) {
                        literalEnd = end
                        i = end - offset
                    } else {
                        while (line.getOrNull(i) == '`') i++
                    }
                }
                line.startsWith("<!--", i) -> {
                    visible.append(line, start, i)
                    inComment = true
                    i += 4
                }
                else -> i++
            }
        }
        return if (inComment) visible.toString() else visible.append(line, start, line.length).toString()
    }
    return text.scanChangelogProse(
        canDefine = { !inComment && literalEnd <= it },
        prepareLine = { line, offset, indentedCode, items, afterBlank, previous ->
            // A wrapped span or target can close partway through a deeply indented line.
            // Resume scanning at its close, but leave standalone code blocks alone.
            if (indentedCode && !inComment && literalEnd <= offset) line
            else clean(line, offset, items, afterBlank, previous)
        },
    ) { prose, _, _, _ -> prose }
}

// Only look ahead once per paragraph. A run in a later item or fence cannot
// close an unmatched opener and turn a real draft into visible text.
private fun String.changelogParagraphEnd(
    line: String, lineEnd: Int, items: ArrayDeque<ChangelogItem>, quote: QuotedBody? = null,
    targets: ChangelogLinkTargets? = null,
): Int {
    val content = line.trimStart(' ', '\t')
    val indent = line.leadingIndentWidth()
    // Comment removal runs before the scanner commits the current line's markers.
    // Resolve its owner without changing the stack used for the cleaned text.
    var firstContent = items.firstOrNull()?.content
    var owner = items.lastOrNull()
    // A quote starts a block, so it cannot lazily continue an item it outdents.
    if ((quote != null && indent < (owner?.content ?: 0)) || indent.returnsToParent(firstContent, owner)) {
        owner = items.lastOrNull { it.content <= indent }
    }
    val offset = content.scanChangelogMarkers(indent) { marker, column ->
        if (marker == indent && indent < (firstContent ?: Int.MAX_VALUE)) firstContent = column
        owner = ChangelogItem(marker, column)
    }
    val base = owner?.content ?: 0
    if (quote != null) {
        if (!quote.body.continuesParagraph(0, 0)) return lineEnd
    } else if (!content.drop(offset).continuesParagraph(indent, base)) return lineEnd
    var end = lineEnd
    while (end < length) {
        val next = indexOf('\n', end + 1).let { if (it < 0) length else it }
        val wrap = substring(end + 1, next)
        val width = wrap.leadingIndentWidth()
        if (width.returnsToParent(firstContent, owner)) break
        wrap.paragraphWrap(width, base, quote) { targets?.continueQuote(end, it) } ?: break
        end = next
    }
    return end
}

// Expand disclosures before tracking lazy lines: a summary can insert paragraph
// breaks and shift every subsequent line number. Leave fenced examples alone.
private fun String.expandChangelogDisclosures(): String {
    if ('<' !in this) return this
    return transformChangelogProse { prose, _, _ ->
        prose.lineSequence().joinToString("\n") { line ->
            line.replace(detailsTagRegex, "")
                .replace(summaryTagRegex) { match -> "\n**${match.groupValues[1]}**\n" }
        }
    }
}

internal fun String.sanitizePatchChangelogMarkdown(): String =
    withoutChangelogComments().expandChangelogDisclosures().transformChangelogProse { prose, parents, _ ->
        prose.normalizeCodeIndentedListBlocks(parents).escapeDoubleBracketLinks()
    }

private fun String.escapeDoubleBracketLinks(): String {
    var start = indexOf("[[")
    if (start < 0) return this
    val output = StringBuilder(length)
    var copied = 0
    var linkEnd = -1
    while (start >= 0) {
        val labelStart = start + 2
        val labelEnd = indexOf(']', labelStart)
        if (labelEnd < 0) break
        // All openers before this ']' share the same label end and destination.
        var next = labelEnd + 1
        if (labelEnd > labelStart && getOrNull(next) == '(') {
            val linkStart = next + 1
            // A failed destination can contain another opener. Reuse its first ')'.
            if (linkEnd < linkStart) linkEnd = indexOf(')', linkStart)
            if (linkEnd < 0) break
            if (linkEnd > linkStart && getOrNull(linkEnd + 1) == ']') {
                output.append(this, copied, start)
                    .append("[\\[").append(this, labelStart, labelEnd).append("\\]](")
                    .append(this, linkStart, linkEnd + 1)
                next = linkEnd + 2
                copied = next
            }
        }
        start = indexOf("[[", next)
    }
    return if (copied == 0) this else output.append(this, copied, length).toString()
}

private fun String.normalizeCodeIndentedListBlocks(parents: List<Int?>): String {
    val lines = split('\n').toMutableList()
    // Only the deeply indented suffix before a blank line can qualify. A
    // shallow line invalidates all earlier candidates in one step.
    var start = -1
    for (index in 0..lines.size) {
        val line = lines.getOrNull(index)
        when {
            line.isNullOrBlank() -> {
                if (start >= 0) {
                    for (i in start until index) lines[i] = lines[i].removeIndentColumns()
                    start = -1
                }
            }
            line.leadingIndentWidth() < CODE_BLOCK_INDENT_WIDTH -> start = -1
            start < 0 && parents[index] == null && line.removeIndentColumns().startsWithListItemMarker() ->
                start = index
        }
    }
    return lines.joinToString("\n")
}

internal fun String.leadingIndentWidth(): Int {
    val contentStart = indexOfFirst { it != ' ' && it != '\t' }
        .takeUnless { it == -1 }
        ?: length
    return substring(0, contentStart).indentWidth()
}

private fun String.indentWidth(): Int =
    fold(0) { columns, char -> columns.afterChar(char) }

internal fun Int.afterChar(char: Char): Int =
    this + if (char == '\t') CODE_BLOCK_INDENT_WIDTH - this % CODE_BLOCK_INDENT_WIDTH else 1

internal fun String.startsWithListItemMarker(): Boolean =
    thematicBreakStart() != 0 && listItemMarkerRegex.matchesAt(this, 0)

// Walk a marker chain once by offset. An empty item has one implied space
// after its marker, regardless of trailing padding on the line.
internal fun String.scanChangelogMarkers(
    indent: Int,
    onIndentedCode: () -> Unit = {},
    onItem: (marker: Int, content: Int) -> Unit,
): Int {
    var offset = 0
    var column = indent
    val breakStart = thematicBreakStart()
    while (true) {
        if (offset == breakStart) return offset
        val marker = listItemMarkerRegex.matchAt(this, offset) ?: return offset
        val start = column
        offset = marker.range.last + 1
        column += offset - marker.range.first
        val emptyContent = column + 1
        while (offset < length && this[offset].isWhitespace()) column = column.afterChar(this[offset++])
        if (offset < length && column - emptyContent >= CODE_BLOCK_INDENT_WIDTH) {
            onItem(start, emptyContent)
            onIndentedCode()
            return length
        }
        onItem(start, if (offset == length) emptyContent else column)
    }
}

private fun String.removeIndentColumns(width: Int = CODE_BLOCK_INDENT_WIDTH): String {
    var columns = 0
    var index = 0
    while (index < length && columns < width) {
        val char = this[index++]
        if (char != ' ' && char != '\t') return this
        columns = columns.afterChar(char)
    }
    return if (columns <= width) substring(index) else " ".repeat(columns - width) + substring(index)
}

private const val CODE_BLOCK_INDENT_WIDTH = 4

/**
 * The renderer does not render HTML blocks. Expose GitHub disclosure contents as
 * ordinary Markdown, while leaving fenced code examples untouched.
 */
internal fun String.transformChangelogProse(
    includeCode: Boolean = true,
    onHiddenBlock: (parentIndent: Int?, outerItemIndent: Int?, quotedOpening: QuotedOpening?) -> Unit = { _, _, _ -> },
    attachedCode: (String) -> String? = { null },
    transform: (prose: String, parents: List<Int?>, quotes: Map<Int, QuotedOpening>) -> String,
): String = scanChangelogProse(
    includeCode,
    attachedCode = attachedCode,
    onHiddenBlock = onHiddenBlock,
    transform = { prose, parents, _, quotes -> transform(prose, parents, quotes) },
)

internal fun String.transformChangelogParagraphs(transform: (String, Int) -> String): String =
    scanChangelogProse(splitParagraphs = true) { prose, _, depth, _ -> transform(prose, depth) }

// Definitions can follow their uses. Index them outside fenced examples.
internal fun String.changelogReferences(): Map<String, String> = buildMap {
    if ("]:" !in this@changelogReferences) return@buildMap
    this@changelogReferences.scanChangelogProse(
        includeCode = false,
        onDefinition = { putIfAbsent(it.key, it.destination) },
    ) { _, _, _, _ -> "" }
}

private data class ChangelogItem(val marker: Int, val content: Int) {
    // Keep compact one-space bullet nesting in existing release notes.
    fun ownsLine(indent: Int, markerLine: Boolean, afterBlank: Boolean): Boolean =
        indent >= content || (markerLine && !afterBlank && indent == marker + 1 && content == indent + 1)
}

// Lazy lines may fall short of every item, but a dedent reaching an ancestor
// starts a new paragraph there. Inline syntax cannot span that boundary.
private fun Int.returnsToParent(firstContent: Int?, item: ChangelogItem?): Boolean =
    firstContent != null && item != null && this >= firstContent && this < item.marker

private fun String.scanChangelogProse(
    includeCode: Boolean = true,
    splitParagraphs: Boolean = false,
    onDefinition: ((ChangelogDefinition) -> Unit)? = null,
    attachedCode: (String) -> String? = { null },
    canDefine: ((Int) -> Boolean)? = null,
    prepareLine: ((
        line: String, offset: Int, indentedCode: Boolean, items: ArrayDeque<ChangelogItem>, afterBlank: Boolean,
        previous: List<QuoteIndent>?,
    ) -> String)? = null,
    onHiddenBlock: (parentIndent: Int?, outerItemIndent: Int?, quotedOpening: QuotedOpening?) -> Unit = { _, _, _ -> },
    transform: (prose: String, parents: List<Int?>, quoteDepth: Int, quotes: Map<Int, QuotedOpening>) -> String,
): String {
    val output = mutableListOf<String>()
    val prose = mutableListOf<String>()
    // For each prose line, record the enclosing marker before opening any new
    // items. Normalization and filtering must agree with the fence scanner.
    val parents = mutableListOf<Int?>()
    // Share the scanner's padding identities with the matcher. A quote can
    // start on any continuation, but never inside a literal code sample.
    val quotes = mutableMapOf<Int, QuotedOpening>()
    var fenceChar: Char? = null
    var fenceLength = 0
    var fenceQuotes: List<QuoteIndent>? = null
    var quotePadding: List<QuoteIndent>? = null
    var quotedParagraph: List<QuoteIndent>? = null
    var paragraphQuoteDepth = 0
    var definitionEnd = -1
    // A fence can interrupt a list item without ending it. Track both the
    // marker column (for matching) and the first content column (for fences).
    val items = ArrayDeque<ChangelogItem>()
    var afterBlank = false
    var fenceBase = 0
    var listCodeBase: Int? = null
    var attached = false
    var inParagraph = false
    // Comment removal also needs the marker padding check in scanDefinition.
    val scanDefinitions = prepareLine != null || "]:" in this

    fun emitListCode(line: String) {
        if (includeCode) output += line
        else if (attached) attachedCode(line)?.let { output += it }
    }

    fun flushProse() {
        if (prose.isNotEmpty()) {
            val result = transform(prose.joinToString("\n"), parents, paragraphQuoteDepth, quotes)
            quotes.clear()
            paragraphQuoteDepth = 0
            parents.clear()
            if (includeCode || result.isNotEmpty()) output += result
            prose.clear()
        }
    }

    // Four columns after a shallow bullet start a separate example. Wide
    // ordered items can require that much padding for ordinary prose.
    fun isStandaloneCode(indent: Int, markerLine: Boolean, base: Int): Boolean =
        afterBlank && !markerLine && indent >= CODE_BLOCK_INDENT_WIDTH && base < CODE_BLOCK_INDENT_WIDTH

    // Resolve the container before scanning titles for comments. Commit
    // ownership only once the entire definition has been recognized.
    fun scanDefinition(
        trimmed: String, indent: Int, lineEnd: Int, previous: List<QuoteIndent>?, onIndentedCode: () -> Unit,
    ) {
        var markerBase = 0
        val offset = trimmed.scanChangelogMarkers(indent, onIndentedCode) { _, column -> markerBase = column }
        val quote = trimmed.quotedBody(indent, offset, previous)
        val content = quote?.body ?: trimmed.drop(offset)
        if (!content.startsWith('[')) return
        if (quote != null && quote.padding == quotedParagraph) return
        val markerLine = offset > 0
        if (quotedParagraph != null && items.isNotEmpty() && indent >= items.last().content &&
            !markerLine && quote == null
        ) return
        if (inParagraph && !markerLine && quote == null &&
            !indent.returnsToParent(items.firstOrNull()?.content, items.lastOrNull())
        ) return

        val parent = if (afterBlank && markerLine && indent < CODE_BLOCK_INDENT_WIDTH) null
            else items.lastOrNull { it.ownsLine(indent, markerLine, afterBlank) }
        val parentBase = parent?.content ?: 0
        if (indent.atCodeIndent(parentBase) ||
            isStandaloneCode(indent, markerLine, parentBase)
        ) return
        val base = if (markerLine) markerBase else parentBase
        val definition = changelogDefinition(content, lineEnd) { next ->
            val width = next.leadingIndentWidth()
            when {
                width < base -> null
                quote == null -> next.removeIndentColumns(base)
                width - base >= CODE_BLOCK_INDENT_WIDTH -> null
                else -> next.trimStart(' ', '\t').quotePrefix(quote.padding, startColumn = width)?.body
            }
        } ?: return

        while (items.lastOrNull() !== parent) items.removeLast()
        if (markerLine) {
            // A definition-only sibling replaces the preceding item's decision.
            flushProse()
            onHiddenBlock(parent?.marker, indent, quote?.let {
                QuotedOpening(" ".repeat(indent) + trimmed.take(offset), markerBase, it)
            })
            trimmed.scanChangelogMarkers(indent) { marker, column -> items.addLast(ChangelogItem(marker, column)) }
        }
        quotePadding = quote?.padding
        definitionEnd = definition.end
        onDefinition?.invoke(definition)
    }

    var nextOffset = 0
    for (raw in lineSequence()) {
        val lineOffset = nextOffset
        nextOffset += raw.length + 1
        var line = raw
        var trimmed = line.trimStart(' ', '\t')
        var indent = line.leadingIndentWidth()
        // Both marker padding and a separate indented paragraph can open
        // list code. Blank lines inside it do not end the example.
        val codeBase = listCodeBase
        if (codeBase != null) {
            if (line.isBlank() || indent.atCodeIndent(codeBase)) {
                emitListCode(line)
                continue
            }
            listCodeBase = null
            attached = false
        }
        if (fenceChar != null) {
            // An unclosed fence ends with its list item. Process the dedented
            // line as prose or a new fence, not as part of the example.
            val quoted = fenceQuotes?.let { trimmed.quotePrefix(it, startColumn = indent) }
            val inside = if (fenceQuotes == null) line.isBlank() || indent >= fenceBase
                else indent - fenceBase in 0..3 && quoted != null
            if (inside) {
                if (includeCode) output += line
                val body = quoted?.body ?: trimmed
                val closingLength = body.takeWhile { it == fenceChar }.length
                if (indent - fenceBase <= 3 && closingLength >= fenceLength &&
                    body.drop(closingLength).isBlank()
                ) {
                    fenceChar = null
                }
                continue
            }
            fenceChar = null
        }
        // Code cannot interrupt a paragraph, but a heading, rule, definition or
        // closed fence ends one without a blank. Check before parsing sample markers.
        if (!inParagraph && quotedParagraph == null && lineOffset > definitionEnd && items.isNotEmpty() &&
            indent >= CODE_BLOCK_INDENT_WIDTH && trimmed.isNotBlank() && canDefine?.invoke(lineOffset) != false
        ) {
            val owner = items.lastOrNull { indent >= it.content }
            if (owner != null && indent.atCodeIndent(owner.content)) {
                while (items.last() !== owner) items.removeLast()
                flushProse()
                onHiddenBlock(owner.marker, null, null)
                listCodeBase = owner.content
                attached = !afterBlank
                afterBlank = false
                quotePadding = null
                emitListCode(line)
                continue
            }
        }
        // A dedent out of the enclosing item ends its quote. Keep padding
        // through fenced lines and multiline definitions, but not plain blanks.
        val previous = quotePadding?.takeIf { indent - (items.lastOrNull()?.content ?: 0) in 0..3 }
        if (lineOffset > definitionEnd) quotePadding = null
        var markerCode = false
        if (scanDefinitions && lineOffset > definitionEnd && canDefine?.invoke(lineOffset) != false) {
            scanDefinition(trimmed, indent, nextOffset - 1, previous) { markerCode = true }
        }
        val previousParagraph = quotedParagraph
        quotedParagraph = null
        if (lineOffset <= definitionEnd) {
            inParagraph = false
            afterBlank = false
            parents += items.lastOrNull()?.marker
            prose += if (includeCode) line else ""
            continue
        }
        if (prepareLine != null) {
            val base = items.lastOrNull()?.content ?: 0
            // Indented code cannot interrupt an open paragraph.
            val indentedCode = markerCode || (!inParagraph && indent.atCodeIndent(base) &&
                (previousParagraph == null || !trimmed.isLazyQuoteWrap(indent, base)) &&
                !trimmed.startsWithListItemMarker())
            line = prepareLine(raw, lineOffset, indentedCode, items, afterBlank, previous)
            if (line !== raw) {
                trimmed = line.trimStart(' ', '\t')
                indent = line.leadingIndentWidth()
            }
        }
        if (line.isBlank()) {
            afterBlank = true
            inParagraph = false
            parents += null
            prose += line
            continue
        }
        val item = items.lastOrNull()
        val base = item?.content ?: 0
        // A lazy wrap of a quoted list paragraph still belongs to the quoted
        // child. Preserve its padding for any explicit quote line that follows.
        if (previousParagraph != null && item != null && trimmed.isLazyQuoteWrap(indent, base)) {
            quotePadding = previousParagraph
            quotedParagraph = previousParagraph
            if (!includeCode) quotes[prose.size] = QuotedOpening("", base, QuotedBody(previousParagraph, trimmed))
            parents += item.marker
            prose += line
            continue
        }
        // Keep the underline with its heading rather than opening a nested bullet.
        if (inParagraph && trimmed.isShortSetextUnderline(indent, base)) {
            inParagraph = false
            parents += item?.marker
            prose += line
            continue
        }
        if (inParagraph && !indent.returnsToParent(items.firstOrNull()?.content, item) &&
            trimmed.continuesParagraph(indent, base)
        ) {
            parents += item?.marker
            prose += line
            continue
        }
        inParagraph = false
        val markerLine = trimmed.startsWithListItemMarker()
        if (afterBlank && markerLine && indent < CODE_BLOCK_INDENT_WIDTH) items.clear()
        while (items.isNotEmpty() && !items.last().ownsLine(indent, markerLine, afterBlank)) {
            items.removeLast()
        }
        if (isStandaloneCode(indent, markerLine, items.lastOrNull()?.content ?: 0) &&
            trimmed.openingFenceLength() == 0
        ) items.clear()
        afterBlank = false
        val parent = items.lastOrNull()
        val canFence = !indent.atCodeIndent(parent?.content ?: 0)
        if (canFence || (parent != null && markerLine)) {
            val offset = trimmed.scanChangelogMarkers(indent, onIndentedCode = {
                listCodeBase = items.last().content
            }) { marker, content ->
                items.addLast(ChangelogItem(marker, content))
            }
            if (listCodeBase != null) {
                // The matcher needs the opening markers to track child ownership.
                // Full notes keep the entire example verbatim, outside prose transforms.
                if (includeCode) {
                    flushProse()
                    output += line
                } else {
                    parents += parent?.marker
                    prose += line
                }
                continue
            }
            val body = trimmed.drop(offset)
            val quoted = trimmed.quotedBody(indent, offset, previous)
            quotePadding = quoted?.padding
            val fence = quoted?.body ?: body
            val markerLength = fence.openingFenceLength()
            if (canFence && markerLength > 0) {
                flushProse()
                fenceBase = items.lastOrNull()?.content ?: 0
                onHiddenBlock(parent?.marker, indent.takeIf { offset > 0 }, quoted?.let {
                    QuotedOpening(line.dropLast(trimmed.length - offset), fenceBase, it)
                })
                fenceQuotes = quoted?.padding
                fenceChar = fence.first()
                fenceLength = markerLength
                if (includeCode) output += line
                continue
            }
            if (!includeCode && quoted != null) {
                val prefix = if (offset == 0) "" else line.dropLast(trimmed.length - offset)
                quotes[prose.size] = QuotedOpening(prefix, items.lastOrNull()?.content ?: 0, quoted)
            }
            if (quoted != null && quoted.isParagraph(previousParagraph)) quotedParagraph = quoted.padding
            // Equals signs only underline a preceding paragraph, not a new item.
            inParagraph = body.isNotEmpty() && (!body.isParagraphBreak() || (offset > 0 && body.startsWith('=')))
        }
        // Ordinary wraps already continued above. Consecutive quote lines
        // can also share inline syntax when their containers are unchanged.
        if (splitParagraphs && (quotedParagraph == null || quotedParagraph != previousParagraph)) {
            flushProse()
            paragraphQuoteDepth = quotedParagraph?.size ?: 0
        }
        parents += parent?.marker
        prose += line
    }
    flushProse()
    return output.joinToString("\n")
}

// Only scan whitespace from the start of a run. The leading tag may already
// have consumed that run, so allow a bare closing tag as well.
private val detailsTagRegex =
    Regex("""^ {0,3}</?details\b[^>]*>[ \t]*|(?:(?<![ \t])[ \t]+)?</details>[ \t]*$""", RegexOption.IGNORE_CASE)
private val summaryTagRegex =
    Regex("""^ {0,3}<summary\b[^>]*>(.*?)</summary>[ \t]*$""", RegexOption.IGNORE_CASE)
