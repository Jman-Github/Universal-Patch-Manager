package app.universal.patch.manager.ui.component.bundle

import app.universal.patch.manager.util.savedAppBasePackage

// Adapted from Morphe, see third-party/NOTICE.
// https://github.com/MorpheApp/morphe-manager/commit/5772368e98f7a60cf686852ca4e50f54d06c1324
internal data class AppChangelogSubject(
    val packageName: String,
    val appNames: Set<String>,
    val patchNames: Set<String>,
    val otherAppNames: Set<String>,
    val currentPackageName: String = packageName,
)

private val genericSegments = setOf(
    "com", "org", "net", "app", "apps", "android", "google", "mobile", "client", "free", "pro",
    "lite", "plus", "beta", "dev", "release", "global", "official", "messenger", "music", "browser"
)
private val scopePrefix = Regex("""^\*\*([^*]+)(?::\*\*|\*\*:)""")
private fun String.compact() = filter(Char::isLetterOrDigit).lowercase()
// Keep word boundaries in the release scope: a removed comment between
// "You" and "Tube" must not manufacture the single word "YouTube".
private fun String.scopeKey() = buildString {
    var space = false
    for (char in this@scopeKey) {
        if (char.isWhitespace()) space = isNotEmpty()
        if (char.isLetterOrDigit()) {
            if (space) append(' ')
            append(char)
            space = false
        }
    }
}.lowercase()

private fun Set<String>.keys() = buildSet {
    for (name in this@keys) {
        add(name.compact())
        add(name.scopeKey())
    }
    remove("")
}

// A bundle may expose package IDs without cached labels. Keep a suffix such as
// youtube.music together, but also recognize reddit in com.reddit.frontpage.
private fun packageAliases(pkg: String): Set<String> {
    val parts = pkg.lowercase().split('.').dropWhile { it.length < 3 || it in genericSegments }
    if (parts.isEmpty()) return emptySet()
    return buildSet {
        add(parts.joinToString(" "))
        // Browser is a product description, while Music distinguishes a sibling app.
        if (parts.last() !in genericSegments || parts.last() == "browser") {
            addAll(parts.filter { it.length >= 3 && it !in genericSegments })
        }
    }
}

// Index destination boundaries backwards so a failed link never consumes
// later syntax or makes us rescan the suffix for the next candidate.
internal class ChangelogLinkTargets(private val text: String) {
    private val bareStop = IntArray(text.length + 1) { text.length }
    private val afterDelimiter = IntArray(text.length) { -1 }

    init {
        var angle = -1
        var single = -1
        var double = -1
        var paren = -1
        var nonSpace = text.length
        for (i in text.indices.reversed()) {
            val char = text[i]
            // A bare destination stops at whitespace or an unmatched close.
            // Jump over balanced groups, even when nested links are malformed.
            bareStop[i] = when {
                char.isWhitespace() || char == ')' -> i
                char == '\\' && i + 1 < text.length && text[i + 1] != '\n' -> bareStop[i + 2]
                char == '(' -> {
                    val close = bareStop[i + 1]
                    if (text.getOrNull(close) == ')') bareStop[close + 1] else -1
                }
                else -> bareStop[i + 1]
            }
            if (char.isWhitespace()) {
                afterDelimiter[i] = nonSpace
                if (char == '\n') angle = -1
                continue
            }
            nonSpace = i
            when (char) {
                '<' -> afterDelimiter[i] = angle
                '(' -> afterDelimiter[i] = paren
                '\'' -> afterDelimiter[i] = single
                '"' -> afterDelimiter[i] = double
            }
            if (char == '\\') continue
            var start = i
            while (start > 0 && text[start - 1] == '\\') start--
            if ((i - start) % 2 != 0) continue
            when (char) {
                // An earlier target cannot cross this unescaped opener.
                '<' -> angle = -1
                '>' -> angle = i + 1
                ')' -> paren = i + 1
                '\'' -> single = i + 1
                '"' -> double = i + 1
            }
        }
    }

    private fun skipSpaces(i: Int) = if (text.getOrNull(i)?.isWhitespace() == true) afterDelimiter[i] else i

    // The block scanner has already established which quote containers continue.
    // Redirect only whitespace leading into that wrap, keeping raw link offsets.
    fun continueQuote(newline: Int, depth: Int) {
        var body = newline + 1
        repeat(depth) {
            while (text.getOrNull(body) == ' ' || text.getOrNull(body) == '\t') body++
            if (text.getOrNull(body) != '>') return
            body++
        }
        val next = skipSpaces(body)
        var i = newline
        while (i >= 0 && text[i].isWhitespace()) {
            afterDelimiter[i--] = next
            if (text.getOrNull(i) == '\n') break
        }
    }

    fun closingParen(start: Int): Int? = destinationEnd(start).takeIf { text.getOrNull(it) == ')' }

    fun definitionDestinationEnd(): Int? {
        val start = skipSpaces(0)
        val end = targetEnd(start)
        return end.takeIf { it > start && (it == text.length || text[it].isWhitespace()) }
    }

    private fun targetEnd(start: Int) = if (text.getOrNull(start) == '<') afterDelimiter[start] else bareStop[start]

    private fun destinationEnd(start: Int): Int {
        var end = targetEnd(skipSpaces(start))
        if (text.getOrNull(end)?.isWhitespace() == true) {
            end = skipSpaces(end)
            when (text.getOrNull(end)) {
                '\'', '"', '(' -> end = skipSpaces(afterDelimiter[end])
            }
        }
        return end
    }
}

private val referenceWhitespace = Regex("""\s+""")

// Markdown limits reference labels to 999 characters. Stop at another opener
// so a series of malformed labels cannot repeatedly scan the same suffix.
private fun String.referenceEnd(open: Int): Int? {
    var i = open + 1
    while (i < length && i - open <= 1000) {
        when (this[i++]) {
            '[' -> return null
            ']' -> return i - 1
            '\\' -> if (i < length) i++
        }
    }
    return null
}

private fun String.referenceKey(open: Int, close: Int) =
    substring(open + 1, close).trim().replace(referenceWhitespace, " ").lowercase()

internal data class ChangelogDefinition(val key: String, val destination: String, val end: Int)

// The comment scanner and reference index must consume exactly the same lines.
internal fun String.changelogDefinition(
    content: String,
    lineEnd: Int,
    continuation: (String) -> String?,
): ChangelogDefinition? {
    var end = lineEnd
    fun nextLine(): String? {
        if (end >= length) return null
        val start = end + 1
        end = indexOf('\n', start).let { if (it < 0) length else it }
        return continuation(substring(start, end))?.takeIf { it.continuesChangelogParagraph(0) }
    }

    // Keep the 999-character limit across soft breaks, including indentation.
    // Stop immediately at an unescaped opener instead of retrying the suffix.
    var line = content
    var offset = 1
    val label = StringBuilder()
    while (true) {
        if (offset == line.length) {
            line = nextLine() ?: return null
            offset = 0
            label.append('\n')
        }
        val char = line[offset++]
        if (char == ']') break
        if (char == '[') return null
        label.append(char)
        if (char == '\\' && offset < line.length) label.append(line[offset++])
        if (label.length > 999) return null
    }
    if (line.getOrNull(offset) != ':' || label.isBlank() || label.length > 999) return null
    val key = label.toString().trim().replace(referenceWhitespace, " ").lowercase()
    var target = line.substring(offset + 1)
    if (target.isBlank()) target = nextLine() ?: return null
    val destinationEnd = ChangelogLinkTargets(target).definitionDestinationEnd() ?: return null
    val destination = target.substring(0, destinationEnd).trimStart()
    var title = target.substring(destinationEnd).trimStart(' ', '\t')
    // A malformed title on a separate line leaves the destination valid.
    val fallback = if (title.isEmpty()) ChangelogDefinition(key, destination, end) else null
    if (title.isEmpty()) {
        if (end == length) return fallback
        title = nextLine()?.trimStart(' ', '\t') ?: return fallback
    }
    val delimiter = when (title.firstOrNull()) {
        '\'' -> '\''
        '"' -> '"'
        '(' -> ')'
        else -> return fallback
    }
    // Scan once up to the first unescaped delimiter or block boundary. A
    // second opener of the same kind also ends the search for this title.
    var i = 1
    while (true) {
        while (i < title.length) {
            when (title[i++]) {
                '\\' -> i++
                '(' -> if (delimiter == ')') return fallback
                delimiter -> return if (title.substring(i).isBlank()) {
                    ChangelogDefinition(key, destination, end)
                } else fallback
            }
        }
        if (end == length) return fallback
        title = nextLine() ?: return fallback
        i = 0
    }
}

private inline fun String.scanChangelogLinks(
    references: Set<String>,
    quoteDepth: Int,
    onReference: (key: String, label: String, start: Int, end: Int) -> Unit,
    onLink: (opening: Int, closing: Int, end: Int) -> Unit,
) {
    val spans = if ('`' in this) codeSpanEnds() else null
    val openings = ArrayDeque<Int>()
    val targets = ChangelogLinkTargets(this)
    if (quoteDepth > 0) {
        for (i in indices) if (this[i] == '\n') targets.continueQuote(i, quoteDepth)
    }
    var i = 0
    while (i < length) {
        when (this[i++]) {
            '\\' -> if (i < length && this[i] != '\n') i++
            '`' -> {
                val end = spans?.get(i - 1)?.takeIf { it != 0 }
                if (end != null) i = end else while (getOrNull(i) == '`') i++
            }
            '[' -> openings.addLast(i - 1)
            ']' -> {
                val opening = openings.removeLastOrNull() ?: continue
                val closing = i - 1
                val inline = if (getOrNull(i) == '(') targets.closingParen(i + 1) else null
                if (inline != null) {
                    i = inline
                } else {
                    if (references.isEmpty()) continue
                    val idEnd = if (getOrNull(i) == '[') referenceEnd(i) else null
                    val key = if (idEnd != null && idEnd > i + 1) {
                        referenceKey(i, idEnd)
                    } else {
                        // Collapsed and shortcut links use their visible label as the ID.
                        if (referenceEnd(opening) != closing) continue
                        referenceKey(opening, closing)
                    }
                    if (key !in references) continue
                    val label = if (idEnd != null && idEnd > i + 1) substring(i, idEnd + 1)
                        else substring(opening, closing + 1)
                    i = idEnd ?: closing
                    onReference(key, label, closing + 1, i + 1)
                }
                i++
                onLink(opening, closing, i)
            }
        }
    }
}

// Keep one destination per used ID, even for thousands of links to a long URL.
// The renderer looks labels up verbatim. Align other spellings with the first
// use, without ever changing a shortcut's visible text.
private fun String.withUsedDefinitions(references: Map<String, String>): String {
    if (references.isEmpty() || '[' !in this) return this
    val labels = linkedMapOf<String, String>()
    // Resolve inline syntax within each retained paragraph. A backtick in a
    // heading or sibling cannot close a code span around an earlier link.
    val body = transformChangelogParagraphs { paragraph, quoteDepth ->
        if ('[' !in paragraph) return@transformChangelogParagraphs paragraph
        var copied = 0
        val result = StringBuilder()
        paragraph.scanChangelogLinks(references.keys, quoteDepth, { key, label, start, end ->
            val canonical = labels.getOrPut(key) { label.replace(referenceWhitespace, " ") }
            if (canonical != label) {
                result.append(paragraph, copied, start).append(canonical)
                copied = end
            }
        }) { _, _, _ -> }
        if (copied == 0) paragraph else result.append(paragraph, copied, paragraph.length).toString()
    }
    if (labels.isEmpty()) return this
    val result = StringBuilder(body).append('\n')
    for ((key, label) in labels) result.append('\n').append(label).append(": ").append(references.getValue(key))
    return result.toString()
}

// Mark the delimiters only after a complete link parses. A single final pass
// preserves literal brackets without repeatedly shifting the remaining text.
// Fold wraps belonging to a scope or link. Keep the remaining paragraph after
// the first unconsumed newline only to resolve backticks in the marker.
private fun String.visibleMarkerText(references: Set<String>, onWrap: () -> Unit): String {
    if ("](" !in this && (references.isEmpty() || '[' !in this)) {
        if ('\n' !in this) return this
        val scope = scopePrefix.find(this)?.value ?: return this
        scope.forEach { if (it == '\n') onWrap() }
        return scope.replace('\n', ' ')
    }
    val hidden = BooleanArray(length)
    val labelEnds = IntArray(length)
    scanChangelogLinks(references, 0, { _, _, _, _ -> }) { opening, closing, end ->
        labelEnds[opening] = closing
        hidden[opening] = true
        hidden.fill(true, closing, end)
    }
    // Measure the complete scope before folding soft breaks. A link may hide
    // delimiters in its target or cover only part of a wrapped app name.
    val scopeEnd = if ('\n' in this) {
        scopePrefix.find(filterIndexed { index, _ -> !hidden[index] })?.range?.last ?: -1
    } else -1
    return buildString {
        var visibleIndex = -1
        var labelEnd = -1
        var afterBreak = false
        for ((index, char) in this@visibleMarkerText.withIndex()) {
            if (!hidden[index]) visibleIndex++
            labelEnd = maxOf(labelEnd, labelEnds[index])
            if (char == '\n') {
                if (!hidden[index]) {
                    if (index >= labelEnd && visibleIndex >= scopeEnd) {
                        append(this@visibleMarkerText, index, this@visibleMarkerText.length)
                        break
                    }
                    while (isNotEmpty() && last().isWhitespace()) setLength(length - 1)
                    append(' ')
                    afterBreak = true
                }
                onWrap()
            } else if (!hidden[index] && !(afterBreak && char.isWhitespace())) {
                if (index > 0 && hidden[index - 1]) separateCodeRuns(char)
                append(char)
                afterBreak = false
            }
        }
    }
}

private fun String.mentionsQuotedPatch(names: Set<String>): Boolean {
    if (names.isEmpty() || '`' !in this) return false
    val spans = codeSpanEnds()
    val limit = indexOf('\n').let { if (it < 0) length else it }
    var i = 0
    while (i < limit) {
        val start = i
        when (this[i++]) {
            '\\' -> if (i < length) i++
            '`' -> {
                while (getOrNull(i) == '`') i++
                val end = spans[start].takeIf { it != 0 } ?: continue
                // A wrapped example owns all inner runs, but the continuation
                // cannot introduce patch evidence of its own.
                if (end > limit) return false
                val content = substring(i, end - (i - start))
                // Markdown removes one padding space on each side of a code span.
                val name = if (content.startsWith(' ') && content.endsWith(' ') && content.any { it != ' ' }) {
                    content.substring(1, content.lastIndex)
                } else content
                if (name.lowercase() in names) return true
                i = end
            }
        }
    }
    return false
}

private class AppChangeMatcher(subject: AppChangelogSubject) {
    private val packageIds = setOf(
        subject.packageName, subject.currentPackageName, savedAppBasePackage(subject.currentPackageName)
    )
    private val labels = subject.appNames.mapTo(mutableSetOf()) { it.trim() }.apply {
        removeAll { label -> packageIds.any { it.equals(label, ignoreCase = true) } }
    }
    private val names = labels.keys()
    private val otherNames = subject.otherAppNames.flatMapTo(mutableSetOf()) { name ->
        if ('.' in name) packageAliases(name) + name else setOf(name)
    }
    private val others = otherNames.keys()
    private val patches = subject.patchNames.keys()
    private val quotedNames = subject.patchNames.mapTo(mutableSetOf()) { it.lowercase() }
    private val aliases = packageAliases(subject.packageName).keys()
    private val proseNames = labels.filter { it.length >= 3 }
    private val mentions = proseNames.map { name ->
        Regex(
            """(?<![\p{L}\p{N}])(?<![\p{L}\p{N}]\.)${Regex.escape(name)}(?![\p{L}\p{N}])(?!\.[\p{L}\p{N}])""",
            RegexOption.IGNORE_CASE
        )
    }
    private val longerNames = otherNames.filter { other ->
        proseNames.any { other.length > it.length && other.contains(it, true) }
    }

    fun matches(marker: String, parent: Boolean?): Boolean {
        val visible = marker.substringBefore('\n')
        val scope = scopePrefix.find(visible)?.groupValues?.get(1)
        if (scope != null) {
            val apps = scope.substringBefore(" - ")
            val keys = apps.split('/', '&', ',').map { it.scopeKey() }
            if (keys.any { it in names }) return true
            // A peer owns its own segment, not the other apps in a shared scope.
            if (keys.any { it !in others && it in aliases }) return true
            return keys.none { it in others } && scope.substringAfter(" - ").scopeKey() in patches
        }
        if (parent != null) return parent
        if (marker.mentionsQuotedPatch(quotedNames)) return true
        val prose = longerNames.fold(visible) { value, name ->
            value.replace(name, " ", ignoreCase = true)
        }
        return mentions.any { it.containsMatchIn(prose) }
    }
}

internal fun String.appChangelogMarkdown(subject: AppChangelogSubject?): String =
    withoutChangelogComments().matchVisibleChangelog(subject)

private fun String.matchVisibleChangelog(subject: AppChangelogSubject?): String {
    if (subject == null) return this
    val matcher = AppChangeMatcher(subject)
    val text = if ('\r' in this) lines().joinToString("\n") else this
    val references = text.changelogReferences()
    // A quote can contain several independent items on one outer bullet.
    // Padding nodes identify their owners even when siblings align exactly.
    class Decision(val keep: Boolean?, val removed: List<Int> = emptyList())
    class Quote(val prefix: String, inherited: Boolean?, val shift: Int) {
        val decisions = mutableMapOf<QuoteIndent, Decision>()
        val outer = Decision(inherited)
        var emitted = prefix.isEmpty()
        var current = Decision(false)

        fun owner(body: QuotedBody): Decision {
            for (level in body.padding.asReversed()) {
                // A fence or definition can open an item without visible marker text.
                // Walk past those items to the nearest enclosing decision.
                var item = if (level === body.marker) level.parent else level
                while (item != null) {
                    decisions[item]?.let { return it }
                    item = item.parent
                }
            }
            return outer
        }

        // A dropped list item contributes padding at its own quote depth.
        // Keep the other levels, including any retained parent's indentation.
        fun decide(body: QuotedBody, marker: QuoteIndent, owner: Decision, keep: Boolean): Decision {
            if (keep) return Decision(true, owner.removed)
            val depth = body.padding.indexOf(marker)
            var parent = marker.parent
            while (parent != null && parent !in decisions) parent = parent.parent
            val removed = owner.removed.getOrNull(depth) ?: 0
            val width = marker.width - (parent?.width ?: 0)
            return Decision(false, List(depth + 1) {
                if (it == depth) removed + width else owner.removed.getOrNull(it) ?: 0
            })
        }

        fun render(line: String): String {
            if (current.removed.isEmpty()) return line
            val start = if (prefix.isNotEmpty() && line.startsWith(prefix)) prefix.length
                else line.length - line.trimStart(' ', '\t').length
            if (line.getOrNull(start) != '>') return line
            // Measure tabs before moving any outer prefix. Expanding the gaps
            // also keeps inner tab stops stable when an outer gap shrinks.
            return buildString {
                append(line, 0, start)
                var column = 0
                for (i in 0 until start) column = column.afterChar(line[i])
                var i = start
                var depth = 0
                while (line.getOrNull(i) == '>') {
                    append('>')
                    i++
                    column++
                    val gap = column
                    while (line.getOrNull(i) == ' ' || line.getOrNull(i) == '\t') {
                        column = column.afterChar(line[i++])
                    }
                    val removed = current.removed.getOrNull(depth++) ?: 0
                    repeat((column - gap - removed).coerceAtLeast(0)) { append(' ') }
                }
                append(line, i, line.length)
            }
        }
    }
    // Match and dedent in source columns. Only the emitted subtree moves when
    // filtering removes the list marker that supplied its indentation.
    class Item(val marker: Int, val keep: Boolean, val shift: Int, val childColumn: Int) {
        var quote: Quote? = null
    }
    val items = mutableListOf<Item>()
    // A quote outside a list has no enclosing item to store its decisions.
    var standalone: Quote? = null
    // Code directly attached to a retained block can explain it, but its
    // literal markers must never start a match or change item ownership.
    fun retainedLine(line: String): String? {
        val item = items.lastOrNull()
        val quote = item?.quote ?: standalone
        if ((quote?.current?.keep ?: item?.keep) != true) return null
        val rendered = quote?.render(line) ?: line
        val shift = quote?.shift ?: item?.shift ?: 0
        if (shift == 0) return rendered
        val width = (rendered.leadingIndentWidth() - shift).coerceAtLeast(0)
        return " ".repeat(width) + rendered.trimStart(' ', '\t')
    }

    fun resumeParent(parentIndent: Int?) {
        while (items.isNotEmpty() && (parentIndent == null || items.last().marker > parentIndent)) {
            items.removeAt(items.lastIndex)
        }
    }
    return text.transformChangelogProse(includeCode = false, onHiddenBlock = { parentIndent, outerItemIndent, quotedOpening ->
        if (outerItemIndent != null || quotedOpening == null) standalone = null
        resumeParent(parentIndent)
        if (quotedOpening == null) items.lastOrNull()?.quote = null
        // All markers on a hidden block line inherit the same decision. Keep the outer
        // one so an intermediate sibling still has a parent after dedenting.
        if (outerItemIndent != null) {
            val owner = items.lastOrNull()
            val item = Item(outerItemIndent, owner?.keep == true, owner?.shift ?: 0, owner?.childColumn ?: 0)
            items.add(item)
            item.quote = quotedOpening?.let { Quote(it.prefix, owner?.keep, item.shift) }
        }
    }, attachedCode = ::retainedLine) { prose, parents, quotes ->
        var wrappedMarker = false
        var markerEnd = -1
        // A blank, a filtered item or a hidden fence interrupts inline syntax.
        // Only consecutive retained lines can be soft wraps. Each fence starts
        // a new prose chunk, and list markers already separate paragraphs.
        var nextWrap: Int? = null
        val lines = prose.lines()
        lines.mapIndexedNotNull { index, line ->
            if (index <= markerEnd) return@mapIndexedNotNull retainedLine(line)
            if (line.isBlank()) {
                // Hidden definitions also leave blank lines. Standalone decisions
                // are keyed by padding nodes, which restart after a real blank.
                if (parents[index] == null) items.lastOrNull()?.quote = null
                return@mapIndexedNotNull null
            }
            resumeParent(parents[index])
            val content = line.trimStart(' ', '\t')
            val indent = line.leadingIndentWidth()
            val markerLine = content.startsWithListItemMarker()
            val parent = items.lastOrNull()
            val opening = quotes[index]
            val body = opening?.quote
            // The scanner includes lazy wraps in the quote. An unquoted block
            // resumes the enclosing item, even without an intervening blank.
            if (markerLine || body == null) {
                standalone = null
                parent?.quote = null
            }
            val active = parent?.quote ?: standalone
            if (active != null && body != null && body.marker == null) active.current = active.owner(body)
            if (!markerLine && body?.marker == null) {
                // A complete wrapped marker retains its own lines, not subsequent
                // flush-left prose. Keep the owner for a following fence.
                if (wrappedMarker && indent == 0 && body == null) return@mapIndexedNotNull null
                val retained = retainedLine(line) ?: return@mapIndexedNotNull null
                val separated = index != nextWrap
                nextWrap = index + 1
                return@mapIndexedNotNull if (separated) "\n$retained" else retained
            }
            if (indent > 3 && parent == null) return@mapIndexedNotNull null
            val inherited = parent?.keep == true
            val childColumn = parent?.childColumn ?: 0
            val shift = if (indent > 3 && !inherited) indent - childColumn else parent?.shift ?: 0
            // Only the innermost marker owns the text. Outer items retain the
            // enclosing decision when a continuation or sibling dedents.
            var base = opening?.base ?: indent
            var indentedCode = false
            val offset = if (!markerLine) 0 else content.scanChangelogMarkers(
                indent, onIndentedCode = { indentedCode = true }
            ) { marker, column ->
                base = column
                items.add(Item(marker, inherited, shift, if (inherited) column - shift else childColumn))
            }
            val quote = active ?: opening?.let { Quote(it.prefix, parent?.keep, shift) }
            var next = index + 1
            val candidate = if (indentedCode) null else content.changelogMarkerText(body, offset, base) {
                // Only look ahead within this item, even for an unfinished link.
                if (next < lines.size && parents[next] == items.lastOrNull()?.marker) lines[next++] else null
            }
            markerEnd = index
            val visible = candidate?.visibleMarkerText(references.keys) { markerEnd++ }
            wrappedMarker = markerEnd > index
            if (quote != null && body?.marker != null) {
                val item = items.lastOrNull()
                if (item == null) standalone = quote else item.quote = quote
                val owner = quote.owner(body)
                val keep = visible != null && matcher.matches(visible, owner.keep)
                quote.current = quote.decide(body, body.marker, owner, keep)
                quote.decisions[body.marker] = quote.current
                if (!keep) return@mapIndexedNotNull null
                // Reattach the enclosing list marker only on the first retained line.
                val output = if (quote.emitted || markerLine) line else quote.prefix + content
                quote.emitted = true
                nextWrap = markerEnd + 1
                return@mapIndexedNotNull retainedLine(output)
            }
            val keep = visible != null && matcher.matches(visible, parent?.keep)
            items[items.lastIndex] = Item(items.last().marker, keep, shift, if (keep) base - shift else childColumn)
            if (quote != null && body != null) {
                quote.current = Decision(keep)
                quote.decisions[body.padding.last()] = quote.current
                quote.emitted = keep
                items.last().quote = quote
            }
            if (keep) nextWrap = markerEnd + 1
            retainedLine(line)
        }.joinToString("\n")
    }.trim('\n').withUsedDefinitions(references)
}

internal fun String.defaultChangelogMarkdown(subject: AppChangelogSubject?): String =
    withoutChangelogComments().run { matchVisibleChangelog(subject).ifBlank { this } }
