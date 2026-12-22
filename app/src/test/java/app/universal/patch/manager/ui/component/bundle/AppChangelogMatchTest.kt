package app.universal.patch.manager.ui.component.bundle

import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser

class AppChangelogMatchTest {
    private val shortUnderlines = listOf("  --", "  -", "     --", "\t-- ")
    private val softWraps = listOf(" --", "      --", "      -", "  --x", "  ordinary wrap")

    @Test fun rendererSeparatesShortUnderlinesFromSoftWraps() {
        for (wrap in shortUnderlines + softWraps) {
            val notes = "- **Reddit:** document `literal <!--\n$wrap\n  example`\n- **YouTube:** unpublished change\n-->"
            val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
            fun ASTNode.containsNode(kind: IElementType): Boolean = type == kind || children.any { it.containsNode(kind) }
            assertEquals(wrap in shortUnderlines, tree.containsNode(MarkdownElementTypes.SETEXT_2), notes)
            assertEquals(wrap in softWraps, tree.containsNode(MarkdownElementTypes.CODE_SPAN), notes)
        }
    }

    @Test fun shortUnderlineCannotExposeDraftRelease() {
        for (line in shortUnderlines) {
            val notes = "- **Reddit:** document `literal <!--\n$line\n  example`\n- **YouTube:** unpublished change\n-->"
            assertEquals(emptyList(), youtubeReleases(notes), notes)
            assertEquals("", match(notes))
        }
    }

    @Test fun shortUnderlineKeepsAppliedPatchAndGuide() {
        for (line in shortUnderlines) {
            val item = "- Document ``use `Hide ads` here\n$line\n  Read [details][guide] then close``"
            val notes = "$item\n\n[guide]: https://example.org/docs"
            assertGuide(notes, true)
            assertEquals(notes, match(notes), notes)
            assertEquals("", match(notes, patches = emptySet()))
            val result = youtubeReleases(notes).single().description
            assertGuide(result, true)
            assertGuide(result.sanitizePatchChangelogMarkdown(), true)
        }
    }

    @Test fun softWrapKeepsPatchExampleAndCommentLiteral() {
        for (line in softWraps) {
            val example = "- Document ``use `Hide ads` here\n$line\n  example``"
            assertEquals(emptyList(), youtubeReleases(example), example)
            val shipped = "- **YouTube:** shipped"
            val notes = "- **Reddit:** document `literal <!--\n$line\n  example`\n$shipped"
            assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
            assertEquals(shipped, youtubeReleases(notes).single().description)
        }
    }

    private val looseItems = listOf(
        "10. **Reddit:** Formatting example:" to 4,
        "- **Reddit:** Formatting example:" to 2,
        "- Outer\n  10. **Reddit:** Formatting example:" to 6,
    )

    private val closedBlocks = listOf(
        "- ### Example" to 2, "- ***" to 2, "- Title\n  ===" to 2, "- Intro\n  ## Heading" to 2,
        "- Title\n  -" to 2, "- Title\n  --" to 2, "- > ### Heading" to 2, "-" to 2,
        "- ```\n  ```" to 2, "- [id]: /url" to 2, "- Outer\n  10. ### Example" to 6,
    )

    @Test fun listParagraphsWithoutABlockEndStillAllowDeepMarkers() {
        for (item in listOf("- > quote", "- ===", "- ###not-a-heading")) {
            val child = "- **YouTube:** shipped"
            val notes = "$item\n      $child"
            val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
            assertEquals(false, tree.inCode(notes.indexOf("YouTube")), item)
            assertEquals(child, match(notes), item)
            assertEquals(child, youtubeReleases(notes).single().description, item)
        }
    }

    @Test fun rendererStartsListCodeAfterClosedBlocks() {
        for ((item, base) in closedBlocks) {
            for (extra in 3..4) {
                val notes = "$item\n${" ".repeat(base + extra)}- **YouTube:** sample\n- **Reddit:** shipped"
                val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
                assertEquals(extra == 4, tree.inCode(notes.indexOf("YouTube")), notes)
                assertEquals(false, tree.inCode(notes.indexOf("shipped")))
            }
        }
    }

    @Test fun codeAfterClosedBlocksCannotSupplyRelease() {
        val shipped = "- **Reddit:** shipped"
        for ((item, base) in closedBlocks) {
            val notes = "$item\n${" ".repeat(base + 4)}- **YouTube:** sample\n$shipped"
            assertEquals(emptyList(), youtubeReleases(notes), item)
            assertEquals("", match(notes), item)
            assertEquals(shipped, match(notes, "Reddit", "com.reddit.frontpage"), item)
            assertEquals(notes, notes.defaultChangelogMarkdown(null).sanitizePatchChangelogMarkdown())
        }
    }

    @Test fun childAfterClosedBlocksStillSuppliesRelease() {
        for ((item, base) in closedBlocks) {
            val child = "- **YouTube:** shipped"
            val notes = "$item\n${" ".repeat(base + 3)}$child"
            assertEquals(child, match(notes), item)
            assertEquals(child, youtubeReleases(notes).single().description, item)
        }
    }

    @Test fun nestedHeadingCodeCannotOverrideEnclosingApp() {
        val notes = "- **Reddit:** parent\n  10. **Facebook:** child\n   ## Heading\n      - **YouTube:** sample"
        assertEquals("", match(notes))
        assertEquals(emptyList(), youtubeReleases(notes))
    }

    private fun ASTNode.inCode(offset: Int): Boolean = offset in startOffset until endOffset &&
        (type == MarkdownElementTypes.CODE_BLOCK || children.any { it.inCode(offset) })

    @Test fun rendererMeasuresLooseCodeFromItemContent() {
        for ((item, base) in looseItems) {
            for (extra in 3..4) {
                val indent = " ".repeat(base + extra)
                for (gap in listOf("\n", "\n\n", "\n\n${indent}Example:\n")) {
                    val notes = "$item$gap$indent- **YouTube:** sample\n- **Reddit:** shipped"
                    val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
                    assertEquals(extra == 4 && gap != "\n", tree.inCode(notes.indexOf("YouTube")), notes)
                    assertEquals(false, tree.inCode(notes.indexOf("shipped")))
                }
            }
        }
    }

    @Test fun looseCodeParagraphCannotSupplyRelease() {
        for ((item, base) in looseItems) {
            val indent = " ".repeat(base + 4)
            val notes = "$item\n\n${indent}Example:\n$indent- **YouTube:** sample\n- **Reddit:** shipped"
            assertEquals(emptyList(), youtubeReleases(notes))
            assertEquals("", match(notes))
            assertEquals(notes, notes.defaultChangelogMarkdown(null).sanitizePatchChangelogMarkdown())
        }
    }

    @Test fun looseCodeMarkerEndsBeforeRealChild() {
        for ((item, base) in looseItems) {
            val indent = " ".repeat(base + 4)
            val child = "- **YouTube:** real"
            val notes = "$item\n\n$indent- **YouTube:** sample\n\n${indent}more\n${indent.dropLast(1)}$child"
            assertEquals(child, match(notes))
            assertEquals(child, youtubeReleases(notes).single().description)
        }
    }

    @Test fun looseCodeReturnsToParentProse() {
        val item = "10. **YouTube:** intro"
        val detail = "    Actual details"
        val notes = "$item\n\n        Example:\n        - sample\n$detail"
        assertEquals("$item\n\n$detail", match(notes))
    }

    @Test fun looseChildAndOpenParagraphMarkerStillMatch() {
        for ((item, base) in looseItems) {
            val child = "- **YouTube:** real"
            for (gap in listOf("\n\n" to 3, "\n" to 4)) {
                val notes = "$item${gap.first}${" ".repeat(base + gap.second)}$child"
                assertEquals(child, match(notes))
                assertEquals(child, youtubeReleases(notes).single().description)
            }
        }
    }

    @Test fun listCodeSampleIsNotAnAppUpdate() {
        val shipped = "- **Reddit:** shipped"
        for ((intro, padding) in listOf("-     Example:" to 6, "10.     Example:" to 8, "- -     Example:" to 8)) {
            for (gap in listOf("\n", "\n\n")) {
                val notes = "$intro$gap${" ".repeat(padding)}- **YouTube:** sample\n$shipped"
                assertEquals(emptyList(), youtubeReleases(notes))
                assertEquals("", match(notes))
                assertEquals(shipped, match(notes, "Reddit", "com.reddit.frontpage"))
                assertEquals(notes, notes.defaultChangelogMarkdown(null).sanitizePatchChangelogMarkdown())
            }
        }
    }

    @Test fun rendererSeparatesListCodeSampleFromChild() {
        for (indent in listOf(2, 5, 6)) {
            val notes = "-     Example:\n${" ".repeat(indent)}- **YouTube:** sample\n- **Reddit:** shipped"
            val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
            assertEquals(true, tree.inCode(notes.indexOf("Example")))
            assertEquals(indent == 6, tree.inCode(notes.indexOf("YouTube")))
            assertEquals(false, tree.inCode(notes.indexOf("Reddit")))
        }
    }

    @Test fun realChildAfterListCodeStillMatches() {
        val child = "  - **YouTube:** real"
        val notes = "-     Example:\n$child\n- **Reddit:** shipped"
        assertEquals(child, match(notes))
        assertEquals(child, youtubeReleases(notes).single().description)
    }

    @Test fun listCodeEndsBeforeShippedChild() {
        val child = "  - **YouTube:** real"
        val notes = "-     Example:\n      - **YouTube:** sample\n$child\n- **Reddit:** shipped"
        assertEquals(child, match(notes))
        assertEquals(child, youtubeReleases(notes).single().description)
    }

    @Test fun quotedDeepWrapCannotExposeDraftRelease() {
        val notes = "> Intro\n>     continued\n> [guide]: /docs \"syntax <!--\"\n- **YouTube:** draft\n-->"
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals("", match(notes))
        assertEquals(notes.substringBefore("<!--").trimEnd(), notes.defaultChangelogMarkdown(null).trimEnd())
    }

    @Test fun quotedDeepWrapLeavesReferenceIdVisible() {
        val item = "- Read [guide][YouTube]"
        val notes = "$item\n\n> Intro\n>     continued\n> [YouTube]: /docs"
        assertEquals(item, match(notes))
        assertEquals(emptyMap(), notes.changelogReferences())
    }

    @Test fun rendererDistinguishesQuotedWrapFromCodeBeforeDefinition() {
        val suffix = "\n>     continued\n> [guide]: /docs \"syntax <!--\"\n- **YouTube:** draft\n-->"
        for (blank in listOf(false, true)) {
            val notes = (if (blank) "> Intro\n>" else "> Intro") + suffix
            val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
            val link = LinkMap.buildLinkMap(tree, notes).getLinkInfo("[guide]")
            assertEquals(if (blank) "/docs" else null, link?.destination?.toString())
            fun ASTNode.containsCode(): Boolean = type == MarkdownElementTypes.CODE_BLOCK || children.any { it.containsCode() }
            assertEquals(blank, tree.containsCode())
        }
    }

    @Test fun quotedCodeAndValidTitlePreserveShippedEvidence() {
        val shipped = "- **YouTube:** shipped"
        val notes = "> Intro\n>\n>     <!-- literal\n> [guide]: /docs \"syntax <!--\"\n$shipped"
        assertEquals(mapOf("guide" to "/docs"), notes.changelogReferences())
        assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
        assertEquals(listOf(shipped), youtubeReleases(notes).map { it.description })
    }

    @Test fun deepGreaterThanCannotExposeDraftRelease() {
        val notes = "Intro\n    >     <!-- draft\n- **YouTube:** hidden\n-->"
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals("", match(notes))
        assertEquals("Intro\n    >", notes.defaultChangelogMarkdown(null).trimEnd())
    }

    @Test fun deepGreaterThanPreservesShippedRelease() {
        val shipped = "- **YouTube:** shipped"
        val notes = "Intro\n    > Use `literal <!--\n    token`\n\n$shipped"
        assertEquals(listOf(shipped), youtubeReleases(notes).map { it.description })
        assertEquals(shipped, match(notes))
        assertEquals(notes, notes.defaultChangelogMarkdown(null))
    }

    @Test fun rendererTreatsDeepGreaterThanAsParagraphText() {
        fun blocks(notes: String): List<IElementType> {
            val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
            fun ASTNode.blocks(): List<IElementType> =
                listOf(type) + children.flatMap { it.blocks() }
            return tree.blocks().filter { it == MarkdownElementTypes.BLOCK_QUOTE ||
                it == MarkdownElementTypes.CODE_BLOCK || it == MarkdownElementTypes.CODE_SPAN }
        }
        val wrapped = "Intro\n    > Use `literal <!--\n    token`\n\n- **YouTube:** shipped"
        assertEquals(listOf(MarkdownElementTypes.CODE_SPAN), blocks(wrapped))
        assertEquals(emptyList(), blocks("Intro\n    >     <!-- draft\n- **YouTube:** hidden\n-->"))
        assertEquals(listOf(MarkdownElementTypes.BLOCK_QUOTE), blocks("Intro\n   > text"))
        assertEquals(listOf(MarkdownElementTypes.CODE_BLOCK), blocks("Intro\n\n    > text"))
    }

    private fun assertGuide(markdown: String, linked: Boolean) {
        val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(markdown)
        fun ASTNode.hasGuide(typeToFind: IElementType): Boolean =
            type == typeToFind && "[details][guide]" in markdown.substring(startOffset, endOffset) ||
                children.any { it.hasGuide(typeToFind) }
        val links = LinkMap.buildLinkMap(tree, markdown)
        assertEquals("https://example.org/docs", links.getLinkInfo("[guide]")?.destination?.toString())
        assertEquals(linked, tree.hasGuide(MarkdownElementTypes.FULL_REFERENCE_LINK), markdown)
        assertEquals(!linked, tree.hasGuide(MarkdownElementTypes.CODE_BLOCK), markdown)
    }

    @Test fun orphanReferenceRendersAsLinkBeforeAndAfterSanitizing() {
        val filtered = "- **YouTube:** [details][guide]\n- **YouTube:** second fix\n\n[guide]: https://example.org/docs"
        for (padding in listOf("    ", "\t", "  \t")) {
            val notes = "- **Reddit:** parent\n$padding$filtered"
            val result = youtubeReleases(notes).single().description
            assertGuide(result, true)
            assertGuide(result.sanitizePatchChangelogMarkdown(), true)
            assertEquals(filtered, result)
            assertEquals(filtered, match(result))
        }
    }

    @Test fun orphanSubtreeKeepsRelativePaddingThroughDedent() {
        val child = "- **YouTube:** fix\n  continued\n    - detail\n      more\n  back to fix"
        val sibling = "- **YouTube:** second fix\n  more"
        for (padding in listOf("    ", "\t", "  \t", "     ")) {
            val notes = "- **Reddit:** parent\n${child.prependIndent(padding)}\n  peer only\n$sibling"
            assertEquals("$child\n$sibling", youtubeReleases(notes).single().description)
        }
    }

    @Test fun orphanUnderSkippedItemReturnsToRetainedAncestor() {
        val first = "- **YouTube:** parent"
        val detail = "  - **YouTube:** fix\n    continued"
        val last = "  - last detail"
        val notes = "$first\n  - **Reddit:** peer\n${detail.prependIndent("    ")}\n$last"
        assertEquals("$first\n$detail\n$last", match(notes))
    }

    @Test fun retainedParentKeepsNestedReferencePadding() {
        val notes = "- **YouTube:** parent\n    - [details][guide]\n      more\n\n[guide]: https://example.org/docs"
        val result = youtubeReleases(notes).single().description
        assertEquals(notes, result)
        assertGuide(result.sanitizePatchChangelogMarkdown(), true)
    }

    @Test fun literalCodeWithGuideIsNotALinkOrUpdate() {
        val code = "    - **YouTube:** [details][guide]\n\n[guide]: https://example.org/docs"
        assertGuide(code, false)
        assertEquals("", match(code))
        val fenced = "- **Reddit:** parent\n  ```\n${code.prependIndent("  ")}\n  ```"
        assertEquals(emptyList(), youtubeReleases(fenced))
    }

    @Test fun continuedQuotedListFenceKeepsShippedEvidence() {
        assertShippedAfterQuote("> 10. Example\n>     ~~~html\n>     <!--\n>     ~~~", MarkdownElementTypes.CODE_FENCE)
    }

    @Test fun continuedQuotedListDefinitionHidesReferenceId() {
        val notes = "- Read [guide][YouTube]\n\n> 10. Example\n>\n>     [YouTube]: /docs"
        val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
        assertEquals("/docs", LinkMap.buildLinkMap(tree, notes).getLinkInfo("[YouTube]")?.destination?.toString())
        assertEquals("", match(notes))
        assertEquals(emptyList(), youtubeReleases(notes))
    }

    @Test fun quotedListCodeCannotDefineReferences() {
        for (example in listOf(
            "> 10. Example\n>\n>         [YouTube]: /code",
            "> 10. Example\n>     ~~~\n>     [YouTube]: /code\n>     ~~~",
            "> 10. Example\n> - peer\n>\n>       [YouTube]: /code",
            "- > 10. Example\n>     [YouTube]: /code",
        )) assertEquals(emptyMap(), example.changelogReferences(), example)
    }

    @Test fun quotedListProseCannotDefineReferences() {
        val item = "- Read [guide][YouTube]"
        val notes = "$item\n\n> 10. Example\n>     [YouTube]: /docs"
        val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
        assertEquals(null, LinkMap.buildLinkMap(tree, notes).getLinkInfo("[YouTube]"))
        assertEquals(item, match(notes))
    }

    @Test fun quotedListDedentReturnsToParentPadding() {
        for (first in listOf("> 10. - Child", "> 10. Example\n>     - Child")) {
            val notes = "$first\n>\n>     [YouTube]: /docs"
            val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
            assertEquals("/docs", LinkMap.buildLinkMap(tree, notes).getLinkInfo("[YouTube]")?.destination?.toString())
            assertEquals(mapOf("youtube" to "/docs"), notes.changelogReferences())
        }
    }

    @Test fun wrappedQuoteLinkTitleKeepsShippedEvidence() {
        assertShippedAfterQuote("> [docs](path\n> \"syntax <!--\")", MarkdownElementTypes.LINK_TITLE)
    }

    @Test fun wrappedQuoteLinkStopsBeforeRealDraft() {
        val notes = "> [docs](path\n> \"syntax <!--\") <!-- real\n- **YouTube:** draft\n-->\n- **Reddit:** peer"
        assertEquals("", match(notes))
        assertEquals(emptyList(), youtubeReleases(notes))
    }

    @Test fun quotedLinkTitleDoesNotRetainUnusedDefinition() {
        val item = "- **YouTube:** shipped\n  > [docs](path\n  > \"see [guide]\")"
        assertEquals(item, match("$item\n\n[guide]: /unused"))
    }

    @Test fun lazyQuoteCodeKeepsShippedEvidence() {
        assertShippedAfterQuote("- Changes\n  > - Use `<!--\n  token`", MarkdownElementTypes.CODE_SPAN)
    }

    @Test fun lazyQuoteTitleKeepsShippedEvidence() {
        assertShippedAfterQuote("- Changes\n  > - [docs](path\n  \"syntax <!--\")", MarkdownElementTypes.LINK_TITLE)
    }

    @Test fun lazyQuoteLiteralsEndBeforeRealDrafts() {
        for (example in listOf("Use `<!--\n  token`", "[docs](path\n  \"syntax <!--\")")) {
            val prefix = "- Changes\n  > - $example"
            val notes = "$prefix <!-- draft\n- **YouTube:** private\n-->\n- **Reddit:** peer"
            assertEquals("", match(notes))
            assertEquals(emptyList(), youtubeReleases(notes))
            assertEquals("$prefix\n- **Reddit:** peer", notes.sanitizePatchChangelogMarkdown()
                .lines().filter { it.isNotBlank() }.joinToString("\n") { it.trimEnd() })
        }
    }

    @Test fun deeplyIndentedLazyQuoteStillStripsRealDrafts() {
        val prefix = "- Changes\n  > - Example\n      continued"
        val notes = "$prefix <!-- draft\n- **YouTube:** private\n-->"
        assertEquals(prefix, notes.sanitizePatchChangelogMarkdown().trimEnd())
        assertEquals("", match(notes))
        assertEquals(emptyList(), youtubeReleases(notes))
    }

    @Test fun lazyQuoteBreaksCannotExposeDraftEvidence() {
        for (boundary in listOf("", "  ## title", "  ---", "  - peer", "  > - peer", "  ~~~")) {
            val notes = "- Changes\n  > - Use `<!--\n$boundary\n  token`\n\n- **YouTube:** draft"
            assertEquals("- Changes\n  > - Use `", notes.defaultChangelogMarkdown(null).trimEnd(), boundary)
            assertEquals("", match(notes))
            assertEquals(emptyList(), youtubeReleases(notes))
        }
    }

    @Test fun wrappedQuoteCodeCannotHideShippedEvidence() {
        assertShippedAfterQuote("> Use `<!--\n> token`", MarkdownElementTypes.CODE_SPAN)
    }

    @Test fun indentedQuoteCodeCannotHideShippedEvidence() {
        assertShippedAfterQuote(">     <!--", MarkdownElementTypes.CODE_BLOCK)
    }

    private fun assertShippedAfterQuote(example: String, kind: IElementType) {
        val shipped = "- **YouTube:** shipped"
        val notes = "$example\n\n$shipped"
        val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
        fun ASTNode.containsExample(): Boolean =
            type == kind && "<!--" in notes.substring(startOffset, endOffset) || children.any { it.containsExample() }
        assertEquals(true, tree.containsExample(), example)
        assertEquals(shipped, match(notes))
        assertEquals(shipped, youtubeReleases(notes).single().description)
    }

    @Test fun quoteCodeStopsBeforeRealDrafts() {
        for (prefix in listOf(
            "> Use `<!--\n> token`", ">     <!--", "> >     <!--", "> -     <!--",
        )) {
            val notes = "$prefix\n\n<!--\n- **YouTube:** draft\n-->\n- **Reddit:** peer"
            assertEquals(emptyList(), youtubeReleases(notes))
            assertEquals("", match(notes))
        }
    }

    @Test fun orderedListDefinitionHidesOnlyReferenceId() {
        for (indent in listOf("    ", "\t", "       ")) {
            val notes = "10. Read [the guide][YouTube]\n\n${indent}[YouTube]: /docs"
            assertEquals("", match(notes))
            assertEquals(emptyList(), youtubeReleases(notes))
            assertEquals(notes, notes.defaultChangelogMarkdown(null))
        }
    }

    @Test fun orderedListTitleCannotHideShippedNotes() {
        val shipped = "11. **YouTube:** shipped [guide]"
        val notes = "10. **Reddit:** peer\n\n    [guide]: /docs \"syntax <!--\"\n\n$shipped"
        val expected = "$shipped\n\n[guide]: /docs"
        assertEquals(expected, match(notes))
        assertEquals(expected, youtubeReleases(notes).single().description)
    }

    @Test fun listDefinitionRetainsContinuationAndDestination() {
        val item = "- **YouTube:** see [guide]"
        val notes = "$item\n\n  [guide]: /docs\n  More information"
        val expected = "$item\n\n  More information\n\n[guide]: /docs"
        val result = match(notes)
        assertEquals(expected, result)
        assertEquals(expected, youtubeReleases("$notes\n- **Reddit:** peer\n  Not ours").single().description)
        val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(result)
        assertEquals("/docs", LinkMap.buildLinkMap(tree, result).getLinkInfo("[guide]")?.destination?.toString())
        assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
    }

    @Test fun listDefinitionDedentsToNearestOwner() {
        val item = "10. **YouTube:** see [my guide]"
        val notes = "$item\n    - **Reddit:** child\n\n    [my\n    guide]:\n    /docs\n    Parent detail"
        assertEquals("$item\n\n    Parent detail\n\n[my guide]: /docs", match(notes))
        assertEquals("- **Reddit:** child", match(notes, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun codePaddingAfterListMarkerCannotDefineReference() {
        val item = "10. Read [the guide][YouTube]"
        for (example in listOf("-     [YouTube]: /code", "    -     [YouTube]: /code")) {
            val notes = "$item\n\n$example"
            assertEquals(emptyMap(), notes.changelogReferences())
            assertEquals(item, match(notes))
        }
    }

    @Test fun codePaddedDefinitionExampleCannotHideShippedNotes() {
        val shipped = "- **YouTube:** shipped [guide]"
        val notes = "-     [guide]: /code \"syntax <!--\"\n\n$shipped"
        assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
        assertEquals(shipped, match(notes))
        assertEquals(shipped, youtubeReleases(notes).single().description)
    }

    @Test fun listDefinitionsStopAtCodeAndDedent() {
        val item = "10. Read [the guide][YouTube]"
        for (suffix in listOf(
            "        [YouTube]: /code", "    ~~~\n    [YouTube]: /code\n    ~~~",
            "    [YouTube]:\n   /outside", "    [YouTube]:\n    - /peer",
        )) assertEquals(emptyMap(), "$item\n\n$suffix".changelogReferences(), suffix)
        assertEquals(item, match("$item\n\n    ~~~\n    [YouTube]: /code\n    ~~~"))
        val parent = "- **YouTube:** item"
        assertEquals(parent, match("$parent\n\n  [guide]: /docs\nOutside\n- **Reddit:** peer"))
        assertEquals(parent, match("$parent\n- [guide]: /docs\n  Peer detail"))
    }

    @Test fun differentSpellingsResolveWithOneExactRendererKey() {
        val item = "- **YouTube:** [A][Guide] [B][guide] [GUIDE][] [guide]"
        val expected = "- **YouTube:** [A][Guide] [B][Guide] [GUIDE][Guide] [guide][Guide]\n\n[Guide]: /docs"
        assertEquals(expected, match("$item\n\n[guide]: /docs"))
        assertEquals(expected, match(expected))
    }

    @Test fun headingCannotCloseCodeOverAnEarlierReference() {
        val item = "- **YouTube:** type ` then read [details][guide]\n  ## Literal `"
        val notes = "$item\n  \n[guide]: https://example.org/docs"
        assertGuide(notes, true)
        val result = youtubeReleases(notes).single().description
        assertGuide(result, true)
        assertGuide(result.sanitizePatchChangelogMarkdown(), true)
    }

    @Test fun headingCannotOpenCodeOverALaterReference() {
        val item = "- **YouTube:** update\n  ## Literal `\n  read [details][guide] then type `"
        val notes = "$item\n\n[guide]: https://example.org/docs"
        assertGuide(notes, true)
        val result = youtubeReleases(notes).single().description
        assertGuide(result, true)
        assertGuide(result.sanitizePatchChangelogMarkdown(), true)
    }

    private fun assertSeparatedGuide(separator: String) {
        val first = "- **YouTube:** Type ` to open the console."
        val next = "  Read [details][guide], then press ` again."
        val definition = "[guide]: https://example.org/docs"
        val notes = "$first$separator$next\n\n$definition"
        assertGuide(notes, true)
        val result = youtubeReleases(notes).single().description
        assertGuide(result, true)
        assertGuide(result.sanitizePatchChangelogMarkdown(), true)
        assertEquals("$first\n\n$next\n\n$definition", result)
        assertEquals(result, match(result))
    }

    @Test fun looseParagraphCannotCloseCodeAroundGuide() {
        assertSeparatedGuide("\n\n")
        assertSeparatedGuide("\n  \n\n")
    }

    @Test fun omittedPeerCannotJoinParentCodeSpans() {
        assertSeparatedGuide("\n  - **YouTube Music:** peer\n\n")
        assertSeparatedGuide("\n    - **YouTube Music:** peer\n")
    }

    @Test fun omittedFenceCannotJoinParentCodeSpans() {
        assertSeparatedGuide("\n  ~~~\n  sample\n  ~~~\n")
    }

    @Test fun softWrapStillClosesCodeAroundGuide() {
        val item = "- **YouTube:** Type ` to open the console.\n  Read [details][guide], then press ` again."
        val result = youtubeReleases("$item\n\n[guide]: https://example.org/docs").single().description
        for (text in listOf(result, result.sanitizePatchChangelogMarkdown())) {
            assertEquals(item, text)
            val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(text)
            fun ASTNode.containsExample(): Boolean =
                type == MarkdownElementTypes.CODE_SPAN && "[details][guide]" in text.substring(startOffset, endOffset) ||
                    children.any { it.containsExample() }
            assertEquals(true, tree.containsExample())
        }
    }

    @Test fun droppedPeerParagraphDoesNotSupplyGuide() {
        val keep = "- **YouTube:** shipped"
        val peer = "- **YouTube Music:** Type ` here.\n\n  Read [details][guide], then press ` again."
        val notes = "$peer\n\n[guide]: https://example.org/docs"
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals(keep, youtubeReleases("$keep\n$notes").single().description)
    }

    @Test fun distinctQuotedParagraphsCannotJoinCodeSpans() {
        val item = "- **YouTube:** update\n  > Type ` here.\n\n  > Read [details][guide], then press ` again."
        val notes = "$item\n\n[guide]: https://example.org/docs"
        assertGuide(notes, true)
        val result = youtubeReleases(notes).single().description
        assertGuide(result, true)
        assertGuide(result.sanitizePatchChangelogMarkdown(), true)
        assertEquals(notes, result)
    }

    @Test fun softWrapKeepsReferenceInsideCode() {
        for (wrap in listOf("  continued", "      ## literal", "  ##not-a-heading")) {
            val item = "- **YouTube:** `example [details][guide]\n$wrap`"
            assertEquals(item, match("$item\n\n[guide]: https://example.org/docs"), wrap)
        }
    }

    @Test fun quotedSoftWrapKeepsReferenceInsideCode() {
        val item = "- **YouTube:** fix\n  > `example [details][guide]\n  > continued`"
        assertEquals(item, match("$item\n\n[guide]: https://example.org/docs"))
    }

    @Test fun wrappedReferenceIdKeepsItsDestination() {
        val item = "- **YouTube:** read [details][user\n  guide]"
        val result = match("$item\n\n[user guide]: /docs")
        assertEquals("- **YouTube:** read [details][user guide]\n\n[user guide]: /docs", result)
    }

    @Test fun wrappedReferenceBeforeHeadingStillResolves() {
        val item = "10. **YouTube:** see\n    [details][guide]\n    ## Literal `"
        val result = youtubeReleases("$item\n\n[guide]: https://example.org/docs").single().description
        assertGuide(result, true)
        assertGuide(result.sanitizePatchChangelogMarkdown(), true)
    }

    @Test fun unmatchedCodeInSiblingCannotOrphanReference() {
        val items = "- **YouTube:** `open\n- **YouTube:** [details][guide] `close"
        val notes = "$items\n\n[guide]: /docs"
        assertEquals(notes, match(notes))
    }

    @Test fun wrappedLabelLimitIncludesLineBreak() {
        val id = "YouTube " + "x".repeat(991)
        val item = "- Read [details][$id]"
        assertEquals("", match("$item\n\n[${id.replace(' ', '\n')}]: /docs"))
        assertEquals(item, match("$item\n\n[${id.replace(" ", "\n ")}]: /docs"))
    }

    @Test fun wrappedDefinitionLabelIsNotEvidence() {
        val item = "- Read [guide][YouTube docs]"
        for (definition in listOf("[YouTube\n docs]: /guide", "> [YouTube\n> docs]: /guide")) {
            val notes = "$item\n\n$definition"
            assertEquals("", match(notes))
            assertEquals(emptyList(), youtubeReleases(notes))
            assertEquals(notes, notes.defaultChangelogMarkdown(null))
        }
    }

    @Test fun quotedDefinitionCannotHideShippedEvidence() {
        val item = "- **YouTube:** shipped"
        val notes = "> [guide]: /docs \"syntax <!--\"\n\n$item"
        assertEquals(item, match(notes))
        assertEquals(item, youtubeReleases(notes).single().description)
    }

    @Test fun filteredReferenceResolvesInMarkdownParser() {
        val notes = "- **YouTube:** [details][guide]\n\n[guide]: /docs"
        val result = youtubeReleases(notes).single().description
        val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(result)
        val links = LinkMap.buildLinkMap(tree, result)
        assertEquals("/docs", links.getLinkInfo("[guide]")?.destination?.toString())
        assertEquals(notes, result)
        assertEquals(result, match(result))
    }

    @Test fun onlyRetainedLinksCarryDefinitions() {
        val item = "- **YouTube:** `[sample][code]` [example](/live)\n  Read [more][My docs]"
        val notes = "$item\n- **Reddit:** [peer]\n\n[peer]: /peer\n[code]: /code\n[example]: /unused\n" +
            "> [my\n> docs]: /guide \"literal <!--\"\n\n[MY DOCS]: /duplicate"
        assertEquals("$item\n\n[My docs]: /guide", match(notes))
        assertEquals(match(notes), youtubeReleases(notes).single().description)
    }

    @Test fun invalidWrappedDefinitionsRemainLiteral() {
        val item = "- Read [guide][YouTube docs]"
        for (definition in listOf(
            "[YouTube\n\n docs]: /guide", "[YouTube\n docs]: /guide extra", "[YouTube\n- docs]: /guide",
            "~~~\n[YouTube\n docs]: /guide\n~~~", ">     [YouTube docs]: /guide", "[YouTube docs]:",
        )) assertEquals(item, match("$item\n\n$definition"), definition)
    }

    @Test fun repeatedLinksKeepOneDestination() {
        val item = "- **YouTube:** " + "[info][guide] ".repeat(2048) + "done"
        val notes = "$item\n\n[guide]: /${"x".repeat(8192)}"
        assertEquals(true, notes == match(notes))
    }

    @Test fun multilineReferenceTitleCannotHideShippedEvidence() {
        val shipped = "- **YouTube:** shipped"
        val notes = "[guide]: /docs \"syntax\n  <!-- literal\"\n\n$shipped"
        assertEquals(shipped, match(notes))
        assertEquals(shipped, youtubeReleases(notes).single().description)
    }

    @Test fun multilineReferenceTitleHidesOnlyDefinedId() {
        val notes = "- Read [guide][YouTube]\n\n[YouTube]: /docs \"first\n  second\""
        assertEquals("", match(notes))
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals(notes, notes.defaultChangelogMarkdown(null))
        val visible = notes.replace("[guide]", "[YouTube]")
        assertEquals("- Read [YouTube][YouTube]\n\n[YouTube]: /docs", youtubeReleases(visible).single().description)
    }

    private fun checkReferenceScope(suffix: String) {
        val item = "- [**Reddit:**]$suffix updated `Hide ads`"
        val notes = "$item\n\n[**Reddit:**]: /docs"
        assertEquals("", match(notes))
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals(notes, match(notes, "Reddit", "com.reddit.frontpage", emptySet()))
        assertEquals(notes, notes.defaultChangelogMarkdown(null))
    }

    @Test fun collapsedReferenceKeepsPeerScope() = checkReferenceScope("[]")

    @Test fun shortcutReferenceKeepsPeerScope() = checkReferenceScope("")

    @Test fun undefinedScopesStayLiteralEvenWithOtherDefinitions() {
        for (suffix in listOf("[]", "")) {
            val item = "- [**Reddit:**]$suffix updated `Hide ads`"
            val notes = "$item\n\n[guide]: /docs\n\n~~~\n[**Reddit:**]: /docs\n~~~"
            assertEquals(item, match(notes))
            assertEquals(item, youtubeReleases(notes).single().description)
        }
    }

    @Test fun nextLineDefinitionHidesOnlyReferenceId() {
        val notes = "- Read [the guide][YouTube]\n\n[YouTube]:\n  https://example.test/guide"
        assertEquals("", match(notes))
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals(notes, notes.defaultChangelogMarkdown(null))
        val visible = notes.replace("[the guide]", "[YouTube]")
        assertEquals("- Read [YouTube][YouTube]\n\n[YouTube]: https://example.test/guide", youtubeReleases(visible).single().description)
    }

    @Test fun definitionTitleCannotHideShippedEvidence() {
        val shipped = "- **YouTube:** shipped"
        val notes = "[guide]: /docs \"syntax <!--\"\n\n$shipped"
        assertEquals(shipped, match(notes))
        assertEquals(shipped, youtubeReleases(notes).single().description)
    }

    @Test fun quotedListFenceCannotHideShippedEvidence() {
        val shipped = "- **YouTube:** shipped"
        val notes = "> - ~~~html\n>   <!--\n>   ~~~\n\n$shipped"
        assertEquals(shipped, match(notes))
        assertEquals(shipped, youtubeReleases(notes).single().description)
    }

    @Test fun invalidOrCodeDefinitionsLeaveReferenceIdVisible() {
        val item = "- Read [the guide][YouTube]"
        for (definition in listOf(
            "[YouTube]:\n~~~html\n<!--\n~~~", "[YouTube]:\n---",
            "[YouTube]:\n\n/docs", "[YouTube]:\n  /docs extra", "[YouTube]:\n  <broken",
            "    [YouTube]:\n    /docs", "~~~\n[YouTube]:\n/docs\n~~~", "paragraph\n[YouTube]:\n/docs",
        )) {
            assertEquals(item, youtubeReleases("$item\n\n$definition").single().description)
        }
    }

    @Test fun quotedFenceCannotHideShippedEvidence() {
        val shipped = "- **YouTube:** shipped"
        for (close in listOf("> ~~~\n", "")) {
            val notes = "> ~~~html\n> <!--\n$close\n$shipped"
            assertEquals(shipped, match(notes))
            assertEquals(shipped, youtubeReleases(notes).single().description)
        }
    }

    @Test fun definedReferenceIdIsNotAppEvidence() {
        for (id in listOf("YouTube", "youtube")) {
            val notes = "- Read [the guide][YouTube]\n\n[$id]: https://example.test/guide"
            assertEquals("", match(notes))
            assertEquals(emptyList(), youtubeReleases(notes))
            assertEquals(notes, notes.defaultChangelogMarkdown(null))
        }
    }

    @Test fun visibleReferenceLabelsAndUndefinedIdsRemainEvidence() {
        val visible = "- Read [YouTube][guide]"
        val notes = "$visible\n\n[guide]: https://example.test/guide"
        assertEquals(notes, youtubeReleases(notes).single().description)
        val undefined = "- Read [the guide][YouTube]"
        for (suffix in listOf("", "\n\n~~~\n[YouTube]: /guide\n~~~", "\n\n[YouTube]:")) {
            assertEquals(undefined, youtubeReleases(undefined + suffix).single().description)
        }
    }

    private fun match(
        notes: String,
        app: String = "YouTube",
        pkg: String = "com.google.android.youtube",
        patches: Set<String> = setOf("Hide ads"),
    ) = notes.appChangelogMarkdown(
        AppChangelogSubject(pkg, setOf(app), patches, setOf("YouTube", "YouTube Music", "Reddit", "Facebook") - app)
    )

    private fun youtubeReleases(notes: String) = relevantPatchReleases(
        listOf(PatchBundleChangelogEntry("2.0", notes)), "1.0", "2.0",
        AppChangelogSubject("com.google.android.youtube", setOf("YouTube"), setOf("Hide ads"), setOf("YouTube Music"))
    )

    @Test fun linkTitleTickCannotExposeCommentedRelease() {
        val link = "- [docs](path \"type a `\")"
        val notes = "$link <!-- draft `Hide ads`\n- **YouTube:** unpublished change\n-->"
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals("", match(notes))
        assertEquals(link, notes.defaultChangelogMarkdown(null).trimEnd())
        assertEquals(link, notes.sanitizePatchChangelogMarkdown().trimEnd())
    }

    @Test fun linkTitleCommentCannotHideShippedRelease() {
        val shipped = "- **YouTube:** shipped"
        for (link in listOf("[docs](path \"syntax <!--\")", "[docs](<path> 'syntax <!--')",
            "[docs](a(b) (syntax <!--))", "[docs](path\n  \"syntax <!--\")", "[docs\n  here](path \"<!--\")")) {
            val notes = "- $link\n$shipped"
            assertEquals(listOf(shipped), youtubeReleases(notes).map { it.description }, link)
            assertEquals(shipped, match(notes))
            assertEquals(notes, notes.defaultChangelogMarkdown(null))
            assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
        }
    }

    @Test fun titleDelimitersKeepLabelAndFollowingCodeVisible() {
        val visible = "- [YouTube](path \"<!--\") `literal <!--`"
        val notes = "$visible<!-- draft `Hide ads` -->"
        assertEquals(visible, youtubeReleases(notes).single().description)
        assertEquals(visible, notes.defaultChangelogMarkdown(null))
    }

    @Test fun incompleteAndEscapedLinksCannotProtectDrafts() {
        for (prefix in listOf("[docs](path \"", "docs](path \"", "\\[docs](path \"", "`[docs` ](path \"",
            "[docs\n- text](path \"", "[docs](path \"broken\n- text")) {
            val end = if (prefix == "[docs](path \"") "" else "\")"
            val notes = "- ${prefix}<!--$end\n- **YouTube:** draft\n-->"
            assertEquals(emptyList(), youtubeReleases(notes), prefix)
            assertEquals("- $prefix", notes.defaultChangelogMarkdown(null).trimEnd())
        }
    }

    @Test fun deepHeadingInCodeKeepsShippedSibling() {
        val shipped = "- **YouTube:** shipped"
        val example = "- **Reddit:** document `literal <!--\n      ## example`"
        val notes = "$example\n$shipped"
        assertEquals(shipped, match(notes))
        assertEquals(shipped, youtubeReleases(notes).single().description)
        assertEquals(example, match(notes, "Reddit", "com.reddit.frontpage"))
        assertEquals(notes, notes.defaultChangelogMarkdown(null))
    }

    @Test fun deepHeadingInCodeCannotExposeInnerPatch() {
        val real = "- Update `Hide ads`"
        for ((marker, indent) in listOf("-" to 6, "10." to 8, "-   " to 9)) {
            val example = "$marker Document ``use `Hide ads` here\n${" ".repeat(indent)}## example``"
            assertEquals("", match(example))
            assertEquals(emptyList(), youtubeReleases(example))
            assertEquals(real, youtubeReleases("$example\n$real").single().description)
        }
    }

    @Test fun rendererRecognizesQuoteBlocksOnListMarkers() {
        fun ASTNode.has(kind: IElementType): Boolean = type == kind || children.any { it.has(kind) }
        for ((notes, kind) in listOf(
            "- >     YouTube example" to MarkdownElementTypes.CODE_BLOCK,
            "- > ## **Reddit:** updated `Hide ads`" to MarkdownElementTypes.ATX_2,
            "- > [docs](https://example.org/YouTube\n  > \"guide\")" to MarkdownElementTypes.INLINE_LINK,
            "- > - > [docs](YouTube\n  >   > 'guide')" to MarkdownElementTypes.INLINE_LINK,
            "- >    YouTube" to MarkdownElementTypes.PARAGRAPH,
        )) {
            val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
            assertEquals(true, tree.has(MarkdownElementTypes.BLOCK_QUOTE) && tree.has(kind), notes)
        }
    }

    @Test fun quotedMarkerCodeCannotSupplyAnUpdate() {
        for (prefix in listOf("- >     ", "1. > >     ", "- > -     ", "- - >     ")) {
            val notes = "${prefix}YouTube example"
            assertEquals(emptyList(), youtubeReleases(notes), notes)
            assertEquals("", match(notes))
            assertEquals(notes, notes.defaultChangelogMarkdown(null).sanitizePatchChangelogMarkdown())
            val child = "  - **YouTube:** shipped"
            assertEquals(child, match("$notes\n$child"))
        }
    }

    @Test fun quotedMarkerScopesOutrankSharedPatches() {
        for (prefix in listOf("- > ## ", "1. > ", "* > - > ### ", "- > >")) {
            val notes = "${prefix}**Reddit:** updated `Hide ads`"
            assertEquals(emptyList(), youtubeReleases(notes), notes)
            assertEquals("", match(notes))
            assertEquals(notes, match(notes, "Reddit", "com.reddit.frontpage"))
        }
    }

    @Test fun quotedMarkerLinkHidesWrappedDestination() {
        for (notes in listOf(
            "- > [docs](https://example.org/YouTube\n  > \"guide\")",
            "- > - > [docs](YouTube\n  >   > 'guide')",
            "- > [docs](YouTube\n  >     'guide')",
            "- > [docs](path 'updated `Hide ads`\n  > guide')",
        )) {
            assertEquals(emptyList(), youtubeReleases(notes), notes)
            assertEquals("", match(notes))
            assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
        }
    }

    @Test fun quotedMarkerKeepsVisibleChangesUnderExcludedParents() {
        for (child in listOf("  - > ## **YouTube:** fixed", "  - > **[YouTube](path\n    > 'guide'):** fixed")) {
            val parent = "- **Reddit:** changes"
            val notes = "$parent\n$child"
            assertEquals(child, match(notes), notes)
            assertEquals(child, youtubeReleases(notes).single().description)
            assertEquals(parent, match(notes, "Reddit", "com.reddit.frontpage"))
        }
    }

    @Test fun quotedMarkerKeepsTextAfterWrappedLink() {
        val notes = "- > [docs](path\n  > 'guide') fixes YouTube"
        assertEquals(notes, match(notes))
        assertEquals(notes, youtubeReleases(notes).single().description)
    }

    private val login = "- **Reddit:** fixed login"
    private val playback = "- **YouTube:** fixed playback"

    private fun assertQuotedItems(notes: String, expected: Int) {
        val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
        fun ASTNode.countItems(): Int = (if (type == MarkdownElementTypes.LIST_ITEM) 1 else 0) +
            children.sumOf { it.countItems() }
        assertEquals(expected, tree.countItems(), notes)
        assertEquals(true, tree.children.single().children.single().children.any {
            it.type == MarkdownElementTypes.BLOCK_QUOTE
        }, notes)
    }

    @Test fun rendererSeparatesQuotedSiblingBullets() {
        assertQuotedItems("- > $login\n  > $playback", 3)
    }

    @Test fun laterQuotedBulletRestoresOuterMarker() {
        for ((opening, wrap) in listOf("- > " to "  > ", "1. > > " to "   > > ", "- - > " to "    > ")) {
            val notes = "$opening$login\n$wrap$playback"
            val result = match(notes)
            assertEquals("$opening$playback", result)
            assertEquals(result, youtubeReleases(notes).single().description)
            assertEquals(notes, notes.defaultChangelogMarkdown(null).sanitizePatchChangelogMarkdown())
            if (opening == "- > ") assertQuotedItems(result.sanitizePatchChangelogMarkdown(), 2)
        }
    }

    @Test fun laterQuotedPeerCannotInheritFirstMatch() {
        val notes = "- > $playback\n  > $login\n  >   private wrap\n  >   - private child"
        assertEquals("- > $playback", match(notes))
        assertEquals("- > $playback", youtubeReleases(notes).single().description)
        assertEquals(notes.replace("$playback\n  > ", ""), match(notes, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun quotedChildrenReturnToNearestOwner() {
        val parent = "- > $playback"
        val shared = "  >   - shared detail\n  >     wrapped detail\n  >   back to parent"
        val notes = "$parent\n  >   $login\n  >     private wrap\n$shared\n  > - unrelated\n- **YouTube:** end"
        assertEquals("$parent\n$shared\n- **YouTube:** end", match(notes))
    }

    @Test fun quotedSiblingResolvesWrappedLinksAndDefinitions() {
        val shipped = "- **[YouTube](path\n  >   'guide'):** see [docs][ref]\n  >   more"
        val definition = "[ref]: https://example.org"
        val notes = "- > $login\n  > $shipped\n  > - [docs](YouTube\n  >   'guide')\n\n$definition"
        val result = match(notes)
        assertEquals("- > $shipped\n\n$definition", result)
        val rendered = result.sanitizePatchChangelogMarkdown()
        val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(rendered)
        fun ASTNode.hasLink(): Boolean = type == MarkdownElementTypes.INLINE_LINK || children.any { it.hasLink() }
        assertEquals(true, tree.hasLink())
        assertEquals("https://example.org", LinkMap.buildLinkMap(tree, rendered).getLinkInfo("[ref]")?.destination?.toString())
    }

    @Test fun quotedSiblingScopeStopsAtDedent() {
        val notes = "- **Reddit:** group\n  - > $login\n    > $playback\n    >   retained\n    - unrelated\n  - private\n- **YouTube:** end"
        assertEquals("  - > $playback\n    >   retained\n- **YouTube:** end", match(notes))
    }

    private fun assertPromotedGuide(source: String, expected: String) {
        val definition = "\n\n[guide]: https://example.org/docs"
        val notes = source + definition
        assertGuide(notes, true)
        assertGuide(notes.sanitizePatchChangelogMarkdown(), true)
        val filtered = youtubeReleases(notes).single().description
        assertEquals(expected + definition, filtered)
        assertEquals(filtered, match(notes))
        assertGuide(filtered, true)
        assertGuide(filtered.sanitizePatchChangelogMarkdown(), true)
    }

    private val orderedPeer = "> 10. **Reddit:** parent"
    private val guideItem = "- **YouTube:** [details][guide]"

    @Test fun nestedQuotePromotesGuidePastOrderedPeer() {
        assertPromotedGuide("$orderedPeer\n>     > $guideItem", "> > $guideItem")
    }

    @Test fun tabbedQuotePromotesGuideByColumns() {
        assertPromotedGuide("$orderedPeer\n>  \t   $guideItem\n>  \t     details", ">  $guideItem\n>    details")
    }

    @Test fun nestedQuotePromotesEveryRemovedLevel() {
        val parents = "$orderedPeer\n>     $orderedPeer"
        for (prefix in listOf("", "> ")) {
            assertPromotedGuide("$parents\n>     >     $prefix$guideItem", "> > $prefix$guideItem")
        }
    }

    @Test fun nestedQuoteKeepsRetainedAncestorPadding() {
        val top = "> - **YouTube:** top"
        assertPromotedGuide("$top\n>   10. **Reddit:** parent\n>       > $guideItem", "$top\n>   > $guideItem")
    }

    @Test fun nestedQuoteMovesWrappedMarkerAndContinuationTogether() {
        val child = "> - **[YouTube](path\n>   'guide'):** [details][guide]\n>   continue"
        assertPromotedGuide("$orderedPeer\n${child.prependIndent(">     ")}", child.prependIndent("> "))
    }

    @Test fun quotedCodeAndRetainedOrderedParentsKeepTheirIndent() {
        val parent = "> 10. **YouTube:** parent"
        val retained = "$parent\n>     > $guideItem"
        assertPromotedGuide(retained, retained)
        for (prefix in listOf(">     > ", ">  \t   ")) {
            val code = "$prefix$guideItem\n\n[guide]: https://example.org/docs"
            assertGuide(code, false)
            assertEquals("", match(code))
            assertEquals(emptyList(), youtubeReleases(code))
        }
    }

    @Test fun deepQuotedMatchMovesOutOfCodeIndent() {
        val notes = "- > $login\n  >   - subgroup\n  >     $playback\n  >       details\n  > - unrelated"
        val result = match(notes).sanitizePatchChangelogMarkdown()
        assertEquals("- > $playback\n  >   details", result)
        assertQuotedItems(result, 2)
    }

    @Test fun quotedFenceOnOpeningBulletEndsBeforeSibling() {
        val notes = "- > - ```\n  >   $login\n  >   ```\n  > $playback"
        assertEquals("- > $playback", match(notes))
        assertEquals("", match(notes, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun quotedListAfterIntroUsesItsOwnScopes() {
        val notes = "- > Changes\n  > $login\n  > $playback"
        assertEquals("- > $playback", match(notes))
        assertEquals("- > $login", match(notes, "Reddit", "com.reddit.frontpage"))
    }

    private fun checkContinuationLists(parent: String, keepParent: Boolean) {
        for ((first, second) in listOf(login to playback, playback to login)) {
            val notes = "$parent\n  > $first\n  > $second"
            assertQuotedItems(notes, 3)
            val expected = if (keepParent) "$parent\n  > $playback" else "  > $playback"
            val result = match(notes)
            assertEquals(expected, result, notes)
            assertEquals(result, youtubeReleases(notes).single().description)
            assertEquals(notes, notes.defaultChangelogMarkdown(null).sanitizePatchChangelogMarkdown())
            val rendered = result.sanitizePatchChangelogMarkdown()
            if (keepParent) assertQuotedItems(rendered, 2) else {
                val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(rendered)
                val quote = tree.children.single()
                assertEquals(MarkdownElementTypes.BLOCK_QUOTE, quote.type)
                assertEquals(true, quote.children.any { it.type == MarkdownElementTypes.UNORDERED_LIST })
            }
        }
    }

    @Test fun neutralParentAllowsQuotedContinuationMatches() {
        checkContinuationLists("- Changes", false)
    }

    @Test fun matchedParentExcludesQuotedContinuationPeers() {
        checkContinuationLists("- **YouTube:** changes", true)
    }

    @Test fun excludedParentAllowsQuotedContinuationMatches() {
        checkContinuationLists("- **Reddit:** changes", false)
    }

    @Test fun quotedContinuationAfterIntroAndFenceRetainsOrderedMatch() {
        val item = "  > 2. **YouTube:** fixed playback\n  >    details"
        for (intro in listOf("  > intro", "  > ```\n  > $playback\n  > ```")) {
            val notes = "- Changes\n$intro\n  > 1. **Reddit:** login\n$item\n  - unrelated"
            assertEquals(item, match(notes), notes)
        }
    }

    @Test fun quotedContinuationReturnsToMatchingParentAtDedent() {
        val notes = "$playback\n  > > + **Reddit:** login\n  > >   private\n  - shared\n$login"
        assertEquals("$playback\n  - shared", match(notes))
    }

    @Test fun deepQuotedContinuationMovesWithWraps() {
        val notes = "10. Changes\n    > $login\n    > $playback\n    >   details\n    - unrelated"
        val result = match(notes)
        assertEquals("> $playback\n>   details", result)
        val rendered = result.sanitizePatchChangelogMarkdown()
        val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(rendered)
        assertEquals(MarkdownElementTypes.BLOCK_QUOTE, tree.children.single().type)
    }

    private val sharedChild = "- Update `Hide ads`"

    @Test fun standaloneFenceKeepsPeerOwnership() {
        val notes = "> - **Reddit:** login\n>   ~~~\n>   example\n>   ~~~\n>   $sharedChild"
        assertEquals("", match(notes))
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals("> - **Reddit:** login\n>   $sharedChild", match(notes, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun standaloneDefinitionKeepsPeerOwnership() {
        val notes = "> $login\n>\n>   [guide]: /path\n>     'title'\n>   $sharedChild"
        assertEquals("", match(notes))
        assertEquals(emptyList(), youtubeReleases(notes))
    }

    @Test fun nestedHiddenItemInheritsQuotedPeer() {
        for (block in listOf("~~~\n  >     example\n  >     ~~~", "[guide]: /path")) {
            val notes = "$playback\n  > $login\n  >   - $block\n  >     $sharedChild"
            assertEquals(playback, match(notes), notes)
            assertEquals(playback, youtubeReleases(notes).single().description, notes)
        }
    }

    private val wrappedQuote = "> - **[YouTube](path\n>   'guide'):** fixed"
    private val restart = ">   Restart the app to apply the fix"

    @Test fun standaloneWrappedMarkerKeepsExplicitContinuation() {
        val notes = "$wrappedQuote\n$restart"
        assertEquals(notes, match(notes))
        assertEquals(notes, youtubeReleases(notes).single().description)
        assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
    }

    @Test fun quotedFenceDedentStartsIndependentItem() {
        val notes = "> $login\n>   ~~~\n>   example\n>   ~~~\n> $sharedChild"
        assertEquals("> $sharedChild", match(notes))
    }

    @Test fun wrappedQuoteRejectsFlushLeftProseAndPeers() {
        assertEquals(wrappedQuote, match("$wrappedQuote\nplain paragraph\n> $login"))
        val item = "  ${wrappedQuote.replace("\n", "\n  ")}\n  $restart"
        assertEquals(item, match("- Changes\n$item\n  > $login"))
    }

    @Test fun standaloneQuotedListsUseTheirOwnScopesAfterDedent() {
        val notes = "- Changes\n  > $login\n> $playback\n>   details\n> $login"
        val result = "> $playback\n>   details"
        assertEquals(result, match(notes))
        assertEquals(result, youtubeReleases(notes).single().description)
        assertEquals(result, match("$result\n> $login"))
        assertEquals("", match(">     $playback\n> $login"))
        assertEquals("", match("> ```\n> $playback\n> ```"))
    }

    private fun assertQuoteSelection(notes: String, expected: String) {
        assertEquals(notes, notes.defaultChangelogMarkdown(null).sanitizePatchChangelogMarkdown())
        assertEquals(expected, match(notes), notes)
        assertEquals(expected, youtubeReleases(notes).single().description)
        assertEquals(expected, expected.sanitizePatchChangelogMarkdown())
    }

    @Test fun headingAfterQuotedPeerRestoresParentInstructions() {
        val parent = "- **YouTube:** playback fix"
        val instructions = "  ## Required after updating YouTube\n  Restart YouTube to apply the fix."
        val notes = "$parent\n  > - **Reddit:** login fix\n$instructions"
        val result = "$parent\n\n$instructions"
        for (text in listOf(notes, result.sanitizePatchChangelogMarkdown())) {
            val item = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(text)
                .children.single().children.single()
            assertEquals(MarkdownElementTypes.LIST_ITEM, item.type)
            assertEquals(true, item.children.any { it.type == MarkdownElementTypes.ATX_2 })
            assertEquals(MarkdownElementTypes.PARAGRAPH, item.children.last().type)
        }
        assertQuoteSelection(notes, result)
    }

    @Test fun headingAfterQuotedMatchExcludesParentInstructions() {
        assertQuoteSelection("$login\n  > $playback\n  ## Login instructions\n  Restart Reddit.", "  > $playback")
    }

    @Test fun fenceAfterQuotedItemRestoresParentOwnership() {
        val sample = "  ~~~\n  - **YouTube:** sample\n  ~~~"
        assertQuoteSelection("$playback\n  > $login\n$sample\n  shared", "$playback\n\n  shared")
        assertQuoteSelection("$login\n  > $playback\n$sample\n  private", "  > $playback")
    }

    @Test fun lazyQuoteWrapsStayWithChildUntilBlockExit() {
        for (wrap in listOf("  lazy\n  next", "      ## literal", "  lazy\n  >   explicit")) {
            val notes = "$login\n  > $playback\n$wrap"
            val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(notes)
            val item = tree.children.single().children.single()
            assertEquals(MarkdownElementTypes.BLOCK_QUOTE, item.children.last().type)
            assertEquals(notes.length, item.children.last().endOffset)
            assertQuoteSelection(notes, "  > $playback\n$wrap")
            assertQuoteSelection("$playback\n  > $login\n$wrap", playback)
        }
    }

    @Test fun quotedHeadingAndFenceEndBeforeParentProse() {
        for (block in listOf("  >   ## quoted", "  >   ~~~\n  >   example\n  >   ~~~")) {
            assertQuoteSelection("$playback\n  > $login\n$block\n  shared", "$playback\n\n  shared")
        }
    }

    @Test fun quoteExitRespectsDedentAndSiblings() {
        assertQuoteSelection("$playback\n  > $login\n  - shared\n$login", "$playback\n  - shared")
        assertQuoteSelection("$login\n  > $playback\n  - private\n$login", "  > $playback")
        assertQuoteSelection("$playback\n  > $login\n## Outside\nUnrelated", playback)
    }

    @Test fun blankAfterQuotedListRestoresParentScope() {
        assertEquals("$playback\n\n  shared", match("$playback\n  > $login\n\n  shared"))
        assertEquals("  > $playback", match("$login\n  > $playback\n\n  private"))
    }

    @Test fun quotedDefinitionKeepsOuterMarkerForNextList() {
        val notes = "- > [ref]: /guide\n  > $login\n  > $playback"
        assertEquals("- > $playback", match(notes))
    }

    @Test fun quotedContinuationCodeCannotSupplyEvidence() {
        for (sample in listOf("\n      > $playback", "  >     $playback", "  > -     $playback",
            "  > - ```\n  >   $playback\n  >   ```", "  > - [docs](YouTube\n  >   'guide')")) {
            val notes = "- Changes\n$sample"
            assertEquals("", match(notes), notes)
            assertEquals(emptyList(), youtubeReleases(notes), notes)
        }
    }

    @Test fun quotedSiblingCodeCannotSupplyEvidence() {
        for (sample in listOf("  >\n  >       $playback", "  > -     $playback", "  > - ```\n  >   $playback\n  >   ```", "  > - [docs](YouTube\n  >   'guide')")) {
            val notes = "- > $login\n$sample"
            assertEquals("", match(notes), notes)
            assertEquals(emptyList(), youtubeReleases(notes), notes)
        }
    }

    @Test(timeout = 10000) fun manyQuotedSiblingsKeepLastMatch() {
        val notes = "- > $login\n" + "  > - [unclosed\n".repeat(3000) + "  > $playback"
        assertEquals("- > $playback", match(notes))
    }

    @Test fun quotedMarkerStopsAtBlockBoundaries() {
        for (line in listOf("  > ## 'guide')", "  > > 'guide')", "  > - 'guide')", "  >\n  > 'guide')")) {
            val notes = "- > [docs](YouTube\n$line"
            assertEquals(notes, match(notes), notes)
        }
        for (item in listOf("- >    YouTube", "- > `Hide ads`", "- > [YouTube](path\n  > 'guide')")) {
            assertEquals(item, match(item))
        }
    }

    @Test fun atxPeerScopeOutranksAppliedPatch() {
        val notes = "- ## **Reddit:** updated `Hide ads`"
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals("", match(notes))
        assertEquals(notes, match(notes, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun atxChildScopeOverridesExcludedParent() {
        val child = "  - ## **YouTube:** fixed playback"
        val notes = "- **Reddit:** changes\n$child"
        assertEquals(listOf(child), youtubeReleases(notes).map { it.description })
        assertEquals(child, match(notes))
        assertEquals("- **Reddit:** changes", match(notes, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun atxLinkedScopesKeepOriginalHeadingAndLinks() {
        for (level in 1..6) {
            val prefix = "1. " + "#".repeat(level) + if (level % 2 == 0) "\t" else "  "
            val peer = "${prefix}[**Reddit:**](url) updated `Hide ads`"
            val own = "${prefix}**[YouTube](url)**: playback ###"
            val notes = "$peer\n$own"
            assertEquals(own, match(notes), notes)
            assertEquals(own, youtubeReleases(notes).single().description, notes)
            assertEquals(own, own.sanitizePatchChangelogMarkdown(), notes)
        }
    }

    @Test fun onlyRenderedHeadingPrefixesIntroduceAtxScopes() {
        fun ASTNode.containsNode(kind: IElementType): Boolean = type == kind || children.any { it.containsNode(kind) }
        val heading = "## **Reddit:**"
        for (label in listOf(heading, "##**Reddit:**", "####### **Reddit:**", "\\$heading",
            "##\u00a0**Reddit:**", "##\u000c**Reddit:**", "[$heading](url)", "`$heading`")) {
            val item = "- $label updated `Hide ads`"
            val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(item)
            assertEquals(label == heading, tree.containsNode(MarkdownElementTypes.ATX_2), item)
            if (label != heading) {
                assertEquals(true, tree.containsNode(MarkdownElementTypes.PARAGRAPH), item)
                assertEquals(item, match(item), item)
            }
        }
    }

    @Test fun headingOnMarkerCannotBorrowClosingTicksFromFollowingProse() {
        val heading = "- ## Document ``use `Hide ads` here"
        assertEquals(heading, youtubeReleases("$heading\n  example``").single().description.lines().first())
    }

    @Test fun realHeadingAndCodeBlockCannotCloseMarkerSpan() {
        val visible = "- Document ``use `Hide ads` here"
        for (boundary in listOf("\n  ## example", "\n     ## example", "\n\n      ## example", "\n  ~~~\n  example")) {
            val notes = "$visible$boundary``"
            assertEquals(visible, youtubeReleases(notes).single().description.lines().first())
        }
        val draft = "- **Reddit:** document `literal <!--\n  ## example`\n- **YouTube:** hidden"
        assertEquals(emptyList(), youtubeReleases(draft))
        assertEquals("", match("- Unrelated\n\n      `Hide ads`"))
    }

    @Test fun wrappedCodeKeepsShippedSiblingAndFullNotes() {
        val example = "- **Reddit:** document `literal <!--\n  token`"
        val shipped = "- **YouTube:** shipped fix"
        val notes = "$example\n$shipped"
        assertEquals(shipped, match(notes))
        assertEquals(shipped, youtubeReleases(notes).single().description)
        assertEquals(example, match(notes, "Reddit", "com.reddit.frontpage"))
        assertEquals(notes, notes.defaultChangelogMarkdown(null))
        assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
    }

    @Test fun wrappedExampleCannotSupplyQuotedPatchEvidence() {
        val example = "- Document ``use `Hide ads` here\n  as an example``"
        val real = "- Update `Hide ads`"
        for (item in listOf(example, example.replace("\n  ", " "), example.replace("Document", "[docs](url)"))) {
            assertEquals(emptyList(), youtubeReleases(item), item)
            assertEquals("", match(item))
            assertEquals(real, youtubeReleases("$item\n$real").single().description)
        }
    }

    @Test fun wrappedExamplesRespectBoundariesAndEarlierPatchEvidence() {
        val example = "``use `Hide ads` here\n  as an example``"
        val item = "- Update `Hide ads` and document $example"
        assertEquals(item, youtubeReleases(item).single().description)
        assertEquals("", match("- **Reddit:** $item"))
        assertEquals("", match("- Document `example\n  only` then `Hide ads`"))
        val unmatched = "- Document ``use `Hide ads` here"
        assertEquals(unmatched, match("$unmatched\n- sibling``"))
    }

    @Test fun deepParagraphDraftCannotSupplyAppRelease() {
        val visible = "- **Reddit:** shipped\n      continuation"
        val notes = "$visible<!-- draft\n- **YouTube:** hidden change\n-->"
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals("", match(notes))
        assertEquals(visible, notes.defaultChangelogMarkdown(null).trimEnd())
        assertEquals(visible, match(notes, "Reddit", "com.reddit.frontpage"))
        val real = "- **YouTube:** real change"
        assertEquals(real, youtubeReleases("$notes\n$real").single().description)
    }

    @Test fun deeplyIndentedSpanCloseCannotExposeDraftRelease() {
        val example = "- **Reddit:** document `literal\n      token`"
        val notes = "$example<!-- draft\n- **YouTube:** hidden change\n-->"
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals("", match(notes))
        assertEquals(example, notes.defaultChangelogMarkdown(null).trimEnd())
        val shipped = "- **YouTube:** shipped fix"
        assertEquals(shipped, youtubeReleases("$notes\n$shipped").single().description)
    }

    @Test fun quotedPatchAfterMixedBackticksSuppliesRelease() {
        val item = "- Document ``a ` character`` and update `Hide ads`"
        assertEquals(listOf(item), youtubeReleases(item).map { it.description })
        assertEquals(item, match(item))
        assertEquals("", match(item, patches = emptySet()))
        assertEquals("", match(item.replace("Document", "**Reddit:** Document")))
    }

    @Test fun onlyCompleteCodeSpansCanNameAppliedPatches() {
        for (example in listOf("``use `Hide ads` here``", "`Hide ads``", "\\`Hide ads`", "``Hide ads`")) {
            assertEquals(emptyList(), youtubeReleases("- Document $example"), example)
        }
        for (patch in listOf("``Hide ads``", "`` Hide ads ``", "`hide ADS`")) {
            val item = "- Update $patch"
            assertEquals(item, youtubeReleases(item).single().description)
        }
    }

    @org.junit.Test(timeout = 5_000)
    fun manyMixedCodeSpansKeepFinalPatchEvidence() {
        val item = "- Document " + "``a ` character`` ".repeat(20_001) + "and update `Hide ads`"
        assertEquals(item.length, youtubeReleases(item).singleOrNull()?.description?.length)
    }

    @Test fun realDraftAfterWrappedCodeStaysHidden() {
        val example = "- **Reddit:** document `literal <!--\n  token`"
        val notes = "$example<!-- draft\n- **YouTube:** hidden `change`\n-->"
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals("", match(notes))
        assertEquals(example, notes.defaultChangelogMarkdown(null).trimEnd())
    }

    @Test fun commentedDraftDoesNotPublishAnAppUpdate() {
        val shipped = "- **Reddit:** shipped change"
        val notes = "<!--\n- **YouTube:** draft change\n\n-->\n$shipped"
        assertEquals(emptyList(), youtubeReleases(notes))
        assertEquals("", match(notes))
        assertEquals(shipped, match(notes, "Reddit", "com.reddit.frontpage"))
        assertEquals(shipped, notes.defaultChangelogMarkdown(null).trim())
    }

    @Test fun commentsCannotSupplyMentionsOrJoinVisibleFragments() {
        for (body in listOf("fixed <!-- YouTube --> playback", "<!-- `Hide ads` --> updated",
            "You<!-- draft -->Tube", "`Hide<!-- draft -->ads`", "**You<!-- draft -->Tube:** draft")) {
            assertEquals("", match("- $body"), body)
            assertEquals(emptyList(), youtubeReleases("- $body"), body)
        }
    }

    @Test fun visibleScopesSurviveInlineAndUnclosedComments() {
        val shipped = "- **YouTube:** shipped change"
        val notes = "- <!-- internal -->**Reddit:** YouTube support\n" +
            "- **YouTube:** shipped<!-- obsolete -->change\n<!--\n```\n-->\n$shipped<!--\n- YouTube draft"
        assertEquals("$shipped\n$shipped", match(notes))
        assertEquals("$shipped\n$shipped", youtubeReleases(notes).single().description)
    }

    @Test fun fenceInfoCannotHideShippedEvidence() {
        val shipped = "- **YouTube:** shipped fix"
        for (fence in listOf("~~~", "```")) {
            for (marker in listOf("", "- ")) {
                val pad = " ".repeat(marker.length)
                val notes = "$marker${fence}html title=\"<!--\"\n$pad-->\n$pad$fence\n$shipped"
                assertEquals(listOf(shipped), youtubeReleases(notes).map { it.description }, notes)
                assertEquals(shipped, match(notes), notes)
                assertEquals(notes, notes.defaultChangelogMarkdown(null), notes)
            }
        }
    }

    @Test fun fencesInsideCommentsCannotPublishDraftEvidence() {
        val shipped = "- **Reddit:** shipped fix"
        for (fence in listOf("~~~", "```")) {
            val notes = "<!-- draft\n${fence}html\n$fence\n- **YouTube:** draft\n-->\n$shipped"
            assertEquals(emptyList(), youtubeReleases(notes), notes)
            assertEquals(shipped, notes.defaultChangelogMarkdown(null).trim(), notes)
        }
    }

    @Test fun fencedCommentDoesNotHideRealUpdate() {
        val shipped = "- **YouTube:** shipped change"
        val notes = "- ~~~html\n  <!--\n  ~~~\n$shipped"
        assertEquals(shipped, youtubeReleases(notes).single().description)
    }

    @Test fun thematicBreaksDoNotOwnIndependentUpdates() {
        val real = "  - fixes YouTube playback"
        for (rule in listOf("* * *", "- - -", "_ _ _", " *\t**  ", "---", "***", "___")) {
            assertEquals(listOf(real), youtubeReleases("$rule\n$real").map { it.description }, rule)
            val notes = "- **Reddit:** parent\n  $rule\n    - mentions YouTube"
            assertEquals(emptyList(), youtubeReleases(notes), rule)
        }
    }

    @Test fun incompleteAngleTargetCannotBorrowAnotherAngleCloser() {
        for (prefix in listOf("[broken](<oops YouTube ", "[broken](<oops YouTube \\\\")) {
            val notes = "- $prefix[docs](<path>)"
            assertEquals(listOf(notes), youtubeReleases(notes).map { it.description })
        }
        val many = "- " + "[broken](<oops ".repeat(20_000) + "YouTube [docs](<path>)"
        assertEquals(many, youtubeReleases(many).single().description)
    }

    @Test fun escapedAnglesAndWrappedTitlesStayHidden() {
        for (notes in listOf(
            "- [docs](<path\\<YouTube\\> guide>)",
            "- [docs](<path> \"guide\n  <YouTube>\")",
            "- [broken](<oops [docs](<YouTube>)",
        )) assertEquals(emptyList(), youtubeReleases(notes), notes)
    }

    @Test fun incompleteAngleTargetDoesNotExposeLaterLinks() {
        checkBrokenPrefix("[broken](<oops ")
    }

    @Test fun incompleteTitleDoesNotExposeLaterLinks() {
        for (quote in listOf("\"", "'", "(")) checkBrokenPrefix("[broken](path ${quote}oops ")
    }

    @Test fun manyBrokenTargetsStillHideTheFinalDestination() {
        val notes = "- " + "[broken](<oops ".repeat(20_000) + "[docs](https://example.test/YouTube)"
        assertEquals(true, youtubeReleases(notes).isEmpty())
    }

    private fun checkBrokenPrefix(prefix: String) {
        val real = "- fixes YouTube playback"
        val hidden = "- $prefix[docs](https://example.test/YouTube)"
        assertEquals(emptyList(), youtubeReleases(hidden), prefix)
        assertEquals(real, youtubeReleases("$hidden\n$real").single().description)
        for (visible in listOf("- ${prefix}YouTube [docs](path)", "- $prefix[YouTube](path)",
            "- $prefix`[docs](YouTube)`", "- $prefix\\[docs](YouTube)")) {
            assertEquals(visible, youtubeReleases(visible).single().description)
        }
    }

    @Test fun completeTargetsKeepEmbeddedLinkSyntaxHidden() {
        for (notes in listOf(
            "- [docs](<oops [YouTube](path)>)",
            "- [docs](path \"oops [YouTube](path)\n  guide\")",
            "- [docs](path 'oops `[YouTube](path)`\n  guide')",
        )) assertEquals(emptyList(), youtubeReleases(notes), notes)
    }

    @Test fun partialLazyWrapBelowAllAncestorsKeepsNestedScope() {
        val notes = "10. **YouTube:** parent\n    - **Reddit:** child\n  wrapped\n      - mentions YouTube"
        assertEquals(notes.substringBefore('\n'), youtubeReleases(notes).single().description)
        assertEquals("- **Reddit:** child\nwrapped\n  - mentions YouTube", match(notes.sanitizePatchChangelogMarkdown(),
            "Reddit", "com.reddit.frontpage"))
    }

    @Test fun carriageReturnBoundariesUseTheSameListOwners() {
        val real = "- fixes YouTube playback"
        assertEquals(real, match("10. **Reddit:** parent\r  ## Heading\r$real"))
    }

    @Test fun shortBlockBreaksReleaseIndependentUpdates() {
        val real = "- fixes YouTube playback"
        for (boundary in listOf("  ## Heading", "\n  new paragraph", "   > quote", "  ---")) {
            val notes = "10. **Reddit:** parent\n$boundary\n    $real"
            assertEquals(listOf(real), youtubeReleases(notes).map { it.description }, boundary)
        }
    }

    @Test fun shortBlockBreaksDoNotAttachPeerDetailsToMatchingItems() {
        val parent = "10. **YouTube:** parent"
        for (boundary in listOf("  ## Heading", "\n  new paragraph", "   > quote", "  ---")) {
            val notes = "$parent\n$boundary\n    - fixes Reddit playback"
            assertEquals(parent, youtubeReleases(notes).single().description, boundary)
        }
    }

    @Test fun shortNestedBreakReturnsToTheEnclosingItem() {
        val parent = "- **YouTube:** parent"
        val child = "  10. **Reddit:** child"
        val detail = "      - detail"
        for (boundary in listOf("   ## Heading", "\n   new paragraph")) {
            val notes = "$parent\n$child\n$boundary\n$detail"
            val retained = boundary.trimStart('\n')
            assertEquals("$parent\n\n$retained\n$detail", youtubeReleases(notes).single().description)
            assertEquals(child, match(notes.sanitizePatchChangelogMarkdown(), "Reddit", "com.reddit.frontpage"))
        }
    }

    @Test fun orderedContentColumnRetainsLooseParagraphAndChildren() {
        val peer = "10. **Reddit:** parent"
        for (line in listOf("  wrapped", "    ## Heading", "\n    new paragraph", "\n\tnew paragraph")) {
            val notes = "$peer\n$line\n    - mentions YouTube"
            assertEquals(emptyList(), youtubeReleases(notes), line)
            assertEquals(notes, match(notes.sanitizePatchChangelogMarkdown(),
                "Reddit", "com.reddit.frontpage"))
        }
    }

    @Test fun lazyWrapDoesNotTurnPeerDetailsIntoUpdates() {
        val peer = "10. **Reddit:** parent\nwrapped\n    - mentions YouTube"
        assertEquals(emptyList(), youtubeReleases(peer))
        assertEquals(peer, match(peer.sanitizePatchChangelogMarkdown(), "Reddit", "com.reddit.frontpage"))
        val real = "    - **YouTube:** real"
        assertEquals(real.trimStart(), youtubeReleases("$peer\n$real").single().description)
    }

    @Test fun lazyWrapRetainsGenuineChildrenAndNestedPeerOwnership() {
        val parent = "10. **YouTube:** parent\nwrapped"
        val detail = "    - real detail"
        val peer = "    - **Reddit:** child\nwrapped again\n        - mentions YouTube"
        val notes = "$parent\n$peer\n$detail"
        assertEquals("$parent\n$detail", youtubeReleases(notes).single().description)
        assertEquals("- **Reddit:** child\nwrapped again\n    - mentions YouTube",
            match(notes.sanitizePatchChangelogMarkdown(), "Reddit", "com.reddit.frontpage"))
        assertEquals("$parent\n$detail", youtubeReleases("$parent\n$detail").single().description)
    }

    @Test fun disclosureExpansionCannotShiftLazyOwnership() {
        val heading = "<details><summary>Changes</summary>\n"
        val peer = "10. **Reddit:** parent\nwrapped\n    - mentions YouTube"
        assertEquals(emptyList(), youtubeReleases("$heading$peer"))
        val real = "- mentions YouTube"
        for (boundary in listOf("\nparagraph", "## Heading", "<summary>Changes</summary>")) {
            val notes = "10. **Reddit:** parent\n$boundary\n    $real"
            assertEquals(real, youtubeReleases(notes).single().description, boundary)
        }
    }

    @Test fun lazyParagraphKeepsTheListFenceAndFollowingChildren() {
        val parent = "10. **Reddit:** example\nwrapped"
        val sample = "$parent\n    ~~~md\n    - **YouTube:** sample\n    ~~~"
        assertEquals(emptyList(), youtubeReleases(sample))
        val child = "    - real detail"
        val real = "11. **YouTube:** real"
        val notes = "$sample\n$child\n$real".sanitizePatchChangelogMarkdown()
        assertEquals(real, match(notes))
        assertEquals("$parent\n$child", match(notes, "Reddit", "com.reddit.frontpage"))
    }

    private fun musicReleases(notes: String) = relevantPatchReleases(
        listOf(PatchBundleChangelogEntry("2.0", notes)), "1.0", "2.0",
        AppChangelogSubject("com.google.android.apps.youtube.music", setOf("YouTube Music"),
            setOf("Hide ads"), setOf("YouTube", "Reddit"))
    )

    private val appliedKey = "Ads [morphe:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa]"

    private fun keyReleases(notes: String) = relevantPatchReleases(
        listOf(PatchBundleChangelogEntry("2.0", notes)), "1.0", "2.0",
        AppChangelogSubject("com.google.android.youtube", setOf("YouTube"), setOf(appliedKey), setOf("Reddit"))
    ).map { it.description }

    @Test fun appliedKeyColonBelongsToThePatchScope() {
        for (end in listOf(":**", "**:")) {
            val item = "- **Shared - $appliedKey$end fixed"
            assertEquals(listOf(item), keyReleases(item))
            assertEquals(emptyList(), keyReleases(item.replace("aaaa", "bbbb")))
        }
    }

    @Test fun peerKeyScopeOutranksBodyMention() {
        for (end in listOf(":**", "**:")) {
            val item = "- **Reddit - $appliedKey$end mentions YouTube"
            assertEquals(emptyList(), keyReleases(item), item)
        }
    }

    @Test fun wrappedKeyScopeKeepsItsAppliedPatch() {
        val wrapped = appliedKey.replace("Ads ", "Ads\n  ")
        for (end in listOf(":**", "**:")) {
            val item = "- **Shared - $wrapped$end fixed"
            assertEquals(listOf(item), keyReleases(item))
            val parent = "- **YouTube:** parent"
            val child = "  - **[Reddit](url) - $appliedKey$end mentions YouTube".replace("Ads ", "Ads\n    ")
            assertEquals(listOf(parent), keyReleases("$parent\n$child"))
        }
    }

    @Test fun wrappedScopeDoesNotGiveTheShorterAppAnUpdate() {
        for (item in listOf("- **YouTube\n  Music:** fixed playback", "- **YouTube\nMusic**: fixed playback")) {
            assertEquals(emptyList(), youtubeReleases(item), item)
            assertEquals(item, musicReleases(item).single().description)
        }
    }

    @Test fun wrappedScopeIncludesTextOutsideTheLink() {
        for (item in listOf(
            "- **[YouTube](yt)\n  Music:** fixed playback",
            "- **YouTube\n  [Music](yt\n  'YouTube'):** fixed playback",
            "- **[YouTube](yt)\n  [Music](music) - Hide\n  ads:** fixes YouTube",
        )) {
            assertEquals(listOf(item), musicReleases(item).map { it.description })
            assertEquals(emptyList(), youtubeReleases(item), item)
        }
    }

    @Test fun wrappedSharedAndNestedScopesOverrideParentEvidence() {
        val shared = "- **[YouTube](yt) /\n  YouTube Music:** shared"
        val child = "  - **YouTube\n    Music:** child mentions YouTube"
        val notes = "$shared\n$child"
        assertEquals(listOf(notes), musicReleases(notes).map { it.description })
        assertEquals(shared, youtubeReleases(notes).single().description)
    }

    @Test fun wrappedPeerScopeOutranksAppliedPatchAndParent() {
        val parent = "- **YouTube:** parent"
        val child = "  - **YouTube Music - Hide\n    ads:** mentions YouTube"
        assertEquals(listOf(parent), youtubeReleases("$parent\n$child").map { it.description })
        assertEquals(listOf(child), musicReleases("$parent\n$child").map { it.description })
    }

    @Test fun incompleteScopesAndOrdinaryProseDoNotBorrowContinuationEvidence() {
        for (item in listOf("- **docs\n  YouTube", "- **docs\n  YouTube:*", "- docs\n  YouTube:** fixed",
            "- **docs\n  `Hide ads`", "- [**docs\n  YouTube:**](broken")) {
            assertEquals(emptyList(), youtubeReleases(item), item)
        }
        for (boundary in listOf("", "  ## Heading", "  > quote", "  ---", "  - child", "  ```\n  ```")) {
            val item = "- **Reddit /\n$boundary\n  YouTube:** fixed"
            assertEquals(emptyList(), youtubeReleases(item), boundary)
        }
    }

    @Test fun wrappedLabelBelongsToTheCompleteAppScope() {
        for (wrap in listOf("\n  ", "\n")) {
            for (item in listOf("- **[YouTube${wrap}Music](url):** fixed", "- [**YouTube${wrap}Music:**](url) fixed",
                "- [YouTube${wrap}Music](url) fixed")) {
                assertEquals(emptyList(), youtubeReleases(item), item)
                assertEquals(item, match(item, "YouTube Music", "com.google.android.apps.youtube.music"))
            }
        }
        assertEquals("", match("- [docs\n  ## YouTube](url)"))
        assertEquals("", match("- [docs\n\n  YouTube](url)"))
        assertEquals("- [YouTube", match("- [YouTube\n- unrelated](url)"))
    }

    @Test fun incompleteLabelsDoNotPromoteContinuationText() {
        assertEquals("", match("- [docs\n  unrelated YouTube"))
        assertEquals("", match("- [docs\n  unrelated YouTube](broken"))
        val many = "- [docs " + "`]` ".repeat(10_000) + "](YouTube)"
        assertEquals("", match(many))
    }

    @Test fun codeSpanBracketsCannotExposeLinkDestinations() {
        for (code in listOf("`]`", "`[`", "``] ` [ ]``")) {
            val item = "- [press $code](https://example.test/YouTube)"
            assertEquals(emptyList(), youtubeReleases(item), item)
            assertEquals("$item fixes YouTube", match("$item fixes YouTube"))
        }
        assertEquals("", match("- [press `unclosed](YouTube)"))
        val literal = "- `[docs](YouTube)`"
        assertEquals(literal, match(literal))
    }

    @Test fun wrappedListParagraphKeepsFencedSamplesOutOfUpdates() {
        for (wrap in listOf("  wrapped description", " one\n   two", "    detail\n  wrapped")) {
            for (fence in listOf("~~~", "```")) {
                val parent = "10. **Reddit:** Example\n$wrap"
                val example = "$parent\n    ${fence}md\n    - **YouTube:** sample"
                for (close in listOf("\n    $fence", "")) {
                    val full = "$example$close".sanitizePatchChangelogMarkdown()
                    assertEquals("", match(full), full)
                    assertEquals(parent, match(full, "Reddit", "com.reddit.frontpage"))
                    val real = "11. **YouTube:** real"
                    assertEquals(real, match("$example$close\n$real".sanitizePatchChangelogMarkdown()))
                }
            }
        }
    }

    @Test fun wrappedNestedFenceEndsAtSiblingAndPreservesRealChildren() {
        val parent = "- **Reddit:** parent"
        val child = "  10. **YouTube:** child\n   wrapped"
        val code = "      ~~~md\n      - **YouTube:** sample\n      ~~~"
        val detail = "      - real detail"
        val sibling = "  - other detail"
        val full = "$parent\n$child\n$code\n$detail\n$sibling".sanitizePatchChangelogMarkdown()
        assertEquals("$child\n$detail", match(full))
        assertEquals("$parent\n$sibling", match(full, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun dedentedFencesAfterWrappedTextDoNotSwallowRealSiblings() {
        val parent = "10. **Reddit:** Example\n  wrapped"
        val real = "- **YouTube:** real"
        val notes = "$parent\n  ~~~md\n- **YouTube:** sample\n  ~~~\n$real"
        assertEquals(real, match(notes.sanitizePatchChangelogMarkdown()))
    }

    @Test fun emptyMarkersOwnIndentedFencesUntilCloseOrDedent() {
        for (marker in listOf("10.", "42)", "  -", "  +", "  *", "- +", "1. 2)")) {
            for (fence in listOf("~~~", "```")) {
                val pad = " ".repeat(marker.length + 1)
                val example = "$marker\n$pad${fence}md\n$pad- **YouTube:** sample"
                val real = "- **Reddit:** real"
                for (close in listOf("\n$pad$fence", "")) {
                    val full = "$example$close\n\n$real".sanitizePatchChangelogMarkdown()
                    assertEquals("", match(full), full)
                    assertEquals(real, match(full, "Reddit", "com.reddit.frontpage"), full)
                }
            }
        }
    }

    @Test fun innermostScopeOutranksQuotedPatchAfterConsecutiveMarkers() {
        for (prefix in listOf("- - ", "1. + 10) ", "*\t2)\t", "- ".repeat(10_000))) {
            val peer = "$prefix**Reddit:** updated `Hide ads`"
            assertEquals("", match(peer))
            assertEquals(peer, match(peer, "Reddit", "com.reddit.frontpage"))
            val patch = "${prefix}updated `Hide ads`"
            assertEquals(patch, match(patch))
        }
    }

    @Test fun chainSiblingsResumeOuterOwnershipAfterInnerContinuation() {
        val parent = "- **YouTube:** parent"
        val nested = "  + 1. **Reddit:** peer\n       continuation\n       - detail"
        val sibling = "    * sibling\n      continuation"
        val full = "$parent\n$nested\n$sibling"
        assertEquals("$parent\n$sibling", match(full))
        assertEquals(nested, match(full, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun consecutiveMarkerFencesHideOnlyExamples() {
        for ((markers, width) in listOf("- - " to 4, "1. + 10) " to 9, "*\t2)\t" to 8)) {
            for (fence in listOf("~~~", "```")) {
                val pad = " ".repeat(width)
                val example = "$markers${fence}md\n$pad- **YouTube:** sample\n$pad$fence"
                val real = "- **Reddit:** real"
                val full = "$example\n$real".sanitizePatchChangelogMarkdown()
                assertEquals("", match(full), example)
                assertEquals(real, match(full, "Reddit", "com.reddit.frontpage"), example)
            }
        }
    }

    @Test fun consecutiveMarkerFenceResumesAtIntermediateSibling() {
        val previous = "- **YouTube:** previous"
        val example = "- 1. + ~~~md\n       - **YouTube:** sample"
        val real = "     - **YouTube:** real"
        val notes = "$previous\n$example\n     - unrelated\n$real"
        assertEquals("$previous\n${real.trimStart()}", match(notes.sanitizePatchChangelogMarkdown()))
    }

    @Test fun nonMarkerTextDoesNotOpenANestedFence() {
        val real = "        - **YouTube:** real"
        for (prefix in listOf("- -~~~", "- 1)~~~", "- text - ~~~", "- - ~~", "- - ```a`b")) {
            assertEquals(real.trimStart(), match("$prefix\n$real"), prefix)
        }
    }

    @Test fun deepMarkerChainPreservesRealUpdatesAfterTheClose() {
        val markers = "- ".repeat(10_000)
        val pad = " ".repeat(markers.length)
        val example = "${markers}~~~\n$pad- **YouTube:** sample\n$pad~~~"
        val real = "$pad- **YouTube:** real"
        assertEquals(real.trimStart(), match("$example\n$real".sanitizePatchChangelogMarkdown()))
    }

    @Test fun fenceOnListMarkerCannotSupplyAnUpdate() {
        for (marker in listOf("- ", "* ", "+ ", "1. ", "10) ")) {
            for (fence in listOf("```", "~~~")) {
                val pad = " ".repeat(marker.length)
                val example = "$marker${fence}md\n$pad- **YouTube:** sample\n$pad$fence"
                val real = "- **Reddit:** real change"
                val full = "$example\n$real".sanitizePatchChangelogMarkdown()
                assertEquals("", match(full), example)
                assertEquals(real, match(full, "Reddit", "com.reddit.frontpage"), example)
            }
        }
    }

    @Test fun realItemAfterMarkerFenceStillMatches() {
        val real = "- **YouTube:** real change"
        val example = "1. ~~~md\n   - **Reddit:** sample\n   ~~~"
        assertEquals(real, match("$example\n$real".sanitizePatchChangelogMarkdown()))
    }

    @Test fun realChildAfterMarkerFenceDoesNotInheritThePreviousSibling() {
        val previous = "- **YouTube:** previous"
        val example = "- ~~~md\n  example\n  ~~~"
        val real = "  - **YouTube:** real change"
        val notes = "$previous\n$example\n  - unrelated\n$real"
        assertEquals("$previous\n$real", match(notes.sanitizePatchChangelogMarkdown()))
    }

    @Test fun nestedMarkerFenceKeepsOnlyRealSiblings() {
        val parent = "- **Reddit:** parent"
        val example = "  + ```md\n    - **YouTube:** sample\n    ```"
        val real = "  + **YouTube:** real change"
        val full = "$parent\n$example\n$real".sanitizePatchChangelogMarkdown()
        assertEquals(real, match(full))
        assertEquals(parent, match(full, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun listFenceCannotSupplyAnAppUpdate() {
        val notes = "10. **Reddit:** example\n    ```md\n    - **YouTube:** sample\n    ```"
        val full = notes.sanitizePatchChangelogMarkdown()
        assertEquals("", match(full))
        assertEquals("10. **Reddit:** example", match(full, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun nestedFenceRetainsRealChildrenAndTheirParent() {
        for (indent in listOf("    ", "\t", "  \t")) {
            val parent = "- **Reddit:** parent\n  + **Facebook:** child"
            val code = "${indent}   ~~~~md\n$indent- **YouTube:** sample\n${indent}~~~\n${indent}~~~~"
            val detail = "$indent- mentions YouTube"
            val real = "$indent- **YouTube:** real"
            val notes = "$parent\n\n$code\n$detail\n$real"
            val full = notes.sanitizePatchChangelogMarkdown()
            assertEquals(real.trimStart(), match(full))
            assertEquals(notes, full)
            assertEquals("  + **Facebook:** child\n$detail", match(full, "Facebook", "com.facebook.katana"))
        }
    }

    @Test fun listFenceEndsAtDedentAndDoesNotHideRealUpdates() {
        val real = "- **YouTube:** real"
        val notes = "10. **Reddit:** parent\n    ```md\n    sample\n$real"
        assertEquals(real, match(notes.sanitizePatchChangelogMarkdown()))
        val deep = "        ```md\n    - **YouTube:** real"
        assertEquals("- **YouTube:** real", match("10. **Reddit:** parent\n$deep".sanitizePatchChangelogMarkdown()))
    }

    @Test fun sharedAppScopeMatchesEachNamedAppButNotAnUnrelatedPatchUser() {
        for (separator in listOf(" / ", " & ", ", ")) {
            val line = "* **YouTube${separator}YouTube Music - Hide ads:** fix banner"
            assertEquals(line, match(line))
            assertEquals(line, match(line, "YouTube Music", "com.google.android.apps.youtube.music"))
            assertEquals("", match(line, "Reddit", "com.reddit.frontpage"))
        }
    }

    @Test fun sharedAndBarePatchScopesRequireAnAppliedPatch() {
        for (scope in listOf("Shared - Hide ads", "Hide-Ads")) {
            val line = "- **$scope:** fixed"
            assertEquals(line, match(line))
            assertEquals("", match(line, patches = setOf("Hide banner ads")))
        }
    }

    @Test fun anotherAppWinsOverAPatchPackageSegmentOrBodyMention() {
        assertEquals("", match("* **Reddit - Hide ads:** YouTube `Hide ads`"))
        assertEquals("", match("* **Facebook:** fix", "Messenger", "com.facebook.orca"))
        assertEquals("", match("* **YouTube Music:** fixed"))
    }

    @Test fun unscopedMentionsExcludeDottedIdsLongerNamesAndPlainPatchText() {
        val notes = "* fix YouTube playback\n* fix `Hide ads`"
        assertEquals(notes, match(notes + "\n* YouTube Music only\n* com.youtube.android\n* Hide ads"))
    }

    @Test fun keepOnlyMatchingBulletsOutsideCodeAndRetainTheirContinuation() {
        val line = "* **Brave:** fix\n  extra detail"
        val notes = "```\n* **Brave:** sample\n```\n$line\n* **Android:** unrelated"
        assertEquals(line, match(notes, "Brave Browser", "com.brave.browser"))
    }

    @Test fun uncachedBundlePackagesStillDisambiguateSharedPatchNames() {
        val subject = AppChangelogSubject(
            "com.google.android.youtube", setOf("YouTube"), setOf("Hide ads"),
            setOf("com.reddit.frontpage", "com.google.android.apps.youtube.music")
        )
        val notes = "* **Reddit - Hide ads:** wrong\n* **YouTube Music - Hide ads:** wrong\n* fix YouTube Music"
        assertEquals("", notes.appChangelogMarkdown(subject))
        val shared = "* **YouTube / YouTube Music - Hide ads:** both"
        assertEquals(shared, shared.appChangelogMarkdown(subject))
    }

    @Test fun noSubjectPreservesFullMarkdown() {
        val notes = "## Release\n* **Other:** content\n"
        assertEquals(notes, notes.appChangelogMarkdown(null))
    }

    @Test fun bravePackageAliasMatchesAlongsideKnownReddit() {
        val line = "* **Brave / Reddit:** both"
        assertEquals(line, match(line, "Brave Browser", "com.brave.browser"))
    }

    @Test fun renamedYouTubeMatchesItsPartButNotMusicAlone() {
        val subject = AppChangelogSubject("com.google.android.youtube", setOf("My Player"), setOf("Hide ads"),
            setOf("YouTube Music", "com.google.android.apps.youtube.music"))
        val line = "* **YouTube / YouTube Music - Hide ads:** both"
        assertEquals(line, (line + "\n* **YouTube Music - Hide ads:** peer").appChangelogMarkdown(subject))
    }

    @Test fun musicDoesNotBorrowYouTubeScopeWithoutACachedLabel() {
        val subject = AppChangelogSubject("com.google.android.apps.youtube.music", setOf("My Player"), emptySet(),
            setOf("com.google.android.youtube"))
        assertEquals("", "* **YouTube:** peer".appChangelogMarkdown(subject))
    }

    @Test fun defaultNotesPreserveProseAndUnmatchedReleasesButFilterRealMatches() {
        val subject = AppChangelogSubject("com.brave.browser", setOf("Brave Browser"), emptySet(), setOf("Reddit"))
        val other = "* **Reddit:** unrelated"
        for (notes in listOf("Plain release notes", other, "")) {
            assertEquals(notes, notes.defaultChangelogMarkdown(subject))
        }
        val line = "* **Brave:** fixed"
        assertEquals(line, "$other\n$line".defaultChangelogMarkdown(subject))
    }

    @Test fun renamedMusicUsesItsFullPackageAliasAlongsideYouTube() {
        val subject = AppChangelogSubject("com.google.android.apps.youtube.music", setOf("My Player"),
            setOf("Hide ads"), setOf("com.google.android.youtube"))
        val notes = "* **YouTube / YouTube Music:** shared\n* **YouTube Music:** music"
        assertEquals(notes, (notes + "\n* **YouTube - Hide ads:** peer").appChangelogMarkdown(subject))
    }

    @Test fun uncachedBraveOwnsItsShortScopeEvenWhenThePatchIsShared() {
        val subject = AppChangelogSubject("com.google.android.youtube", setOf("YouTube"),
            setOf("Hide ads"), setOf("com.brave.browser"))
        val notes = "* **Brave / YouTube:** shared\n* **Shared - Hide ads:** applied"
        assertEquals(notes, (notes + "\n* **Brave - Hide ads:** peer").appChangelogMarkdown(subject))
    }

    @Test fun patchSuffixNeverFormsPartOfAnAppNameOrPackageAlias() {
        val peer = "* **YouTube - Music:** peer"
        val shared = "* **YouTube / YouTube Music - Music:** both"
        val applied = "* **Shared - Music:** shared patch\n* **Music:** bare patch"
        for (name in listOf("YouTube Music", "My Player")) {
            val subject = AppChangelogSubject("com.google.android.apps.youtube.music", setOf(name),
                setOf("Music"), setOf("com.google.android.youtube"))
            assertEquals("$shared\n$applied", "$peer\n$shared\n$applied".appChangelogMarkdown(subject))
        }
        assertEquals(peer, match(peer))
    }

    @Test fun separateScopeComponentsCannotCombineIntoAnotherAppName() {
        for (separator in listOf(" / ", " & ", ", ")) {
            val peer = "* **YouTube${separator}Music:** peers"
            assertEquals("", match(peer, "YouTube Music", "com.google.android.apps.youtube.music"))
            assertEquals(peer, match(peer))
        }
    }

    @Test fun sharedBulletAfterBlankLineMatchesWithUpToThreeSpaces() {
        val first = "* **YouTube:** first"
        for (indent in 0..3) {
            val second = " ".repeat(indent) + "* **YouTube / YouTube Music:** second"
            val notes = "$first\n\n$second"
            assertEquals("$first\n$second", match(notes))
            assertEquals(second, match(notes, "YouTube Music", "com.google.android.apps.youtube.music"))
            assertEquals("", match(notes, "Reddit", "com.reddit.frontpage"))
        }
    }

    @Test fun indentedPeersAndTheirChildrenDoNotLeakIntoMatchingLists() {
        val first = "* **YouTube:** first\n  - nested detail\n    continued"
        val peer = "  - **Reddit - Hide ads:** peer\n    peer detail\n   + child"
        val last = "  - another detail\n* **YouTube:** last"
        assertEquals("$first\n$last", match("$first\n$peer\n$last"))
    }

    @Test fun indentedOrderedAndUnorderedItemsMatchIndependentlyAtTheSameDepth() {
        for (marker in listOf("-", "+", "*", "1.", "2)")) {
            val line = "   $marker fix YouTube playback\n     more detail"
            val peer = "   $marker **Reddit:** unrelated\n     unrelated detail"
            assertEquals(line, match("$peer\n$line\n$peer"))
        }
    }

    @Test fun codeAndUnrelatedParentsDoNotSupplyNestedMatches() {
        val notes = "    * **YouTube:** code\n\n  ```\n  * **YouTube:** example\n  ```\n" +
            "* **Reddit:** unrelated\n  - mentions YouTube\n    more detail"
        assertEquals("", match(notes))
    }

    @Test fun indentedContinuationStaysWithItsItemUntilTheNextBullet() {
        val first = "* **YouTube:** first\n\tcontinued"
        val peer = "  - **Reddit:** peer\n  peer continuation"
        val last = "  - **YouTube:** second\n  second continuation"
        assertEquals("$first\n$last", match("$first\n$peer\n$last"))
    }

    @Test fun tabIndentedPeerAndItsChildrenDoNotInheritTheMatchingParent() {
        val first = "* **YouTube:** first"
        val last = "* **YouTube:** last"
        val peer = "\t- **Reddit:** peer"
        assertEquals("$first\n$last", match("$first\n$peer\n$last"))
        val child = "\t\t+ detail\n\t\tcontinued"
        val notes = "$first\n$peer\n$child\n$last"
        assertEquals("$first\n$last", match(notes))
        assertEquals("- **Reddit:** peer\n    + detail\n    continued", match(notes, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun mixedIndentationUsesTabStopsForSiblingsAndChildren() {
        val first = "* **YouTube:** first"
        for (indent in listOf("\t", " \t", "  \t", "   \t")) {
            val peer = "    - **Reddit:** peer"
            val sibling = "${indent}1. detail\n\t  continuation"
            assertEquals("$first\n$sibling", match("$first\n$peer\n$sibling"))
            val nested = "${indent} - child"
            assertEquals(first, match("$first\n$peer\n$nested"))
            assertEquals("", match("${indent}- **YouTube:** code"))
        }
    }

    @Test fun packageFallbackIsNotAProseMentionButStillIdentifiesScopedChanges() {
        val pkg = "com.google.android.youtube"
        val scoped = "* **YouTube:** fix"
        for (fallback in listOf(pkg, pkg.uppercase(), "app.revanced.android.youtube")) {
            val subject = AppChangelogSubject(pkg, setOf(fallback), emptySet(), emptySet(), "app.revanced.android.youtube")
            assertEquals(scoped, ("* Remove $fallback\n$scoped").appChangelogMarkdown(subject))
        }
    }

    @Test fun legitimateLabelsStillMatchAlongsidePackageFallbacks() {
        val pkg = "com.google.android.youtube"
        val subject = AppChangelogSubject(pkg, setOf(pkg, "YouTube", "Player.fm"), setOf("Hide ads"),
            setOf("YouTube Music"))
        val keep = "* fix YouTube\n* update Player.fm\n* fix `Hide ads`"
        val skip = "* Remove $pkg\n* YouTube Music only\n* com.example.Player.fm"
        assertEquals(keep, "$skip\n$keep".appChangelogMarkdown(subject))
    }

    @Test fun currentAndSavedPackageIdentitiesAreNotProseLabels() {
        val original = "com.google.android.youtube"
        val keep = "* **YouTube:** fix\n* update Player.fm"
        for (current in listOf("renamed.app", "org.Example.MyPlayer", "renamed.app__bundle_abcdef012345")) {
            val base = current.substringBefore("__bundle_")
            val labels = setOf(original, current, base.uppercase(), "Player.fm")
            val subject = AppChangelogSubject(original, labels, emptySet(), emptySet(), current)
            val skip = "* remove $original\n* remove $current\n* remove $base"
            assertEquals(keep, "$skip\n$keep".appChangelogMarkdown(subject))
        }
    }

    @Test fun dottedLabelsAreNotDiscardedBasedOnTheirShape() {
        val subject = AppChangelogSubject("com.example.player", setOf("radio.example.fm", "Player.fm"),
            emptySet(), emptySet(), "renamed.app")
        val notes = "* update radio.example.fm\n* update Player.fm"
        assertEquals(notes, notes.appChangelogMarkdown(subject))
    }

    @Test fun deepSharedScopeAfterBlankStillHasAListParent() {
        val first = " * **YouTube:** first"
        val parent = "* **Reddit:** parent"
        for (indent in listOf("    ", "\t", "  \t")) {
            val shared = "$indent- **YouTube / Reddit:** shared\n$indent  detail"
            val notes = "$first\n$parent\n\n$shared".sanitizePatchChangelogMarkdown()
            assertEquals("$first\n- **YouTube / Reddit:** shared\n  detail", match(notes))
            assertEquals("$parent\n$shared", match(notes, "Reddit", "com.reddit.frontpage"))
        }
    }

    @Test fun deepUnscopedDetailsAfterBlankInheritOnlyTheirOwnParent() {
        val keep = "* **YouTube:** parent\n\n    - nested detail\n      continuation"
        val skip = "* **Reddit:** peer\n\n    - nested YouTube mention\n      unrelated"
        val notes = "$keep\n$skip".sanitizePatchChangelogMarkdown()
        assertEquals(keep.replace("\n\n", "\n"), match(notes))
    }

    @Test fun blankLineStillSeparatesShallowListsCodeAndOrdinaryProse() {
        val line = "* **YouTube:** first"
        val notes = "$line\n\n  - unrelated\n\n    - **Reddit:** peer\n\n" +
            "paragraph\n\n    * **YouTube:** code\n\n```\n    * **YouTube:** example\n```"
        assertEquals(line, match(notes))
        assertEquals(line, match("$line\n\n    code example"))
    }

    @Test fun sanitizerKeepsAllNestedSiblingsWithTheirMatchingParent() {
        val notes = "* **YouTube:** parent\n\n    - first detail\n    - second detail"
        val full = notes.sanitizePatchChangelogMarkdown()
        assertEquals(notes.replace("\n\n", "\n"), match(full))
        assertEquals(notes, full.appChangelogMarkdown(null))
    }

    @Test fun sanitizerDoesNotPromotePeerDetailsToStandaloneMentions() {
        val first = "* **YouTube:** first"
        val other = "* **Reddit:** parent\n\n    - first detail\n    - mentions YouTube\n      more detail"
        val full = "$first\n$other".sanitizePatchChangelogMarkdown()
        assertEquals(first, match(full))
        assertEquals(other.replace("\n\n", "\n"), match(full, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun looseDeepSiblingsKeepAncestryAcrossContinuationsAndTabs() {
        for (indent in listOf("    ", "\t", "  \t")) {
            val parent = "* **YouTube:** parent\n  introduction"
            val first = "${indent}1. first\n$indent  continuation"
            val peer = "$indent- **Reddit:** peer\n$indent  - nested mention of YouTube"
            val last = "${indent}2) last\n$indent  more"
            val notes = "$parent\n\n$first\n\n$peer\n\n$last"
            val full = notes.sanitizePatchChangelogMarkdown()
            assertEquals("$parent\n$first\n$last", match(full))
            assertEquals("- **Reddit:** peer\n  - nested mention of YouTube",
                match(full, "Reddit", "com.reddit.frontpage"))
            assertEquals(notes, full)
        }
    }

    @Test fun standaloneIndentedListsStillNormalizeOutsideNestedListsAndFences() {
        val nested = "* parent\n\n    - child"
        val fence = "~~~\n    - example\n~~~"
        val block = "    - first\n      continuation\n    - second\n\n\t+ third"
        val normalized = "- first\n  continuation\n- second\n\n+ third"
        val notes = "$nested\n\nRelease notes\n\n$block\n$fence"
        assertEquals("$nested\n\nRelease notes\n\n$normalized\n$fence", notes.sanitizePatchChangelogMarkdown())
    }

    @Test fun blankBeforePeerContinuationDoesNotPromoteItsChildren() {
        val keep = "* **YouTube:** keep"
        val peer = "* **Reddit:** peer\n\n  More details\n    - mentions YouTube"
        val full = "$keep\n$peer".sanitizePatchChangelogMarkdown()
        assertEquals(keep, match(full))
        assertEquals(peer, match(full, "Reddit", "com.reddit.frontpage"))
        assertEquals("$keep\n$peer", full)
    }

    @Test fun looseIndentedParagraphsAndNestedSiblingsStayWithTheMatchingList() {
        val parent = "* **YouTube:** parent"
        for (indent in listOf("  ", "   ")) {
            val paragraph = "${indent}More details\n$indent continued"
            val children = "\t- first detail\n    - second detail"
            val notes = "$parent\n\n$paragraph\n\n$children"
            val full = notes.sanitizePatchChangelogMarkdown()
            assertEquals("$parent\n\n$paragraph\n$children", match(full))
            assertEquals(notes, full)
            assertEquals("", match(full, "Reddit", "com.reddit.frontpage"))
        }
    }

    @Test fun blankBeforeCodeOrUnindentedParagraphEndsListOwnership() {
        val parent = "* **YouTube:** parent"
        for (text in listOf("paragraph", "    code example", "\tcode example")) {
            val full = "$parent\n\n$text\n\n    - **Reddit:** independent".sanitizePatchChangelogMarkdown()
            assertEquals(parent, match(full))
            assertEquals("- **Reddit:** independent", match(full, "Reddit", "com.reddit.frontpage"))
        }
    }

    @Test fun dedentedParagraphReturnsToMatchingParentAfterPeerChild() {
        val parent = "* **YouTube:** parent"
        val paragraph = "  More about the parent"
        for (indent in listOf("    ", "\t", "  \t")) {
            val child = "$indent- **Reddit:** child"
            val notes = "$parent\n$child\n\n$paragraph".sanitizePatchChangelogMarkdown()
            assertEquals("$parent\n\n$paragraph", match(notes))
            assertEquals(child.trimStart(), match(notes, "Reddit", "com.reddit.frontpage"))
        }
    }

    @Test fun dedentedParagraphDoesNotLeakFromPeerParentIntoMatchingChild() {
        val parent = "* **Reddit:** parent"
        val child = "    - **YouTube:** child\n      detail"
        val paragraph = "  Parent only\n    - unscoped sibling"
        for (gap in listOf("\n", "\n\n")) {
            val notes = "$parent\n$child$gap$paragraph".sanitizePatchChangelogMarkdown()
            assertEquals(child.trimIndent(), match(notes))
            assertEquals("$parent\n\n$paragraph", match(notes, "Reddit", "com.reddit.frontpage"))
        }
    }

    @Test fun parentDedentCannotCompleteChildScopeOrLink() {
        val parent = "- **Reddit:** parent"
        for (scope in listOf("**Facebook /\n  YouTube:** fixed", "**[Facebook /\n  YouTube](url):** fixed")) {
            val notes = "$parent\n    - $scope"
            assertEquals(emptyList(), youtubeReleases(notes), notes)
            assertEquals("", match(notes))
            assertEquals(notes, match(notes, "Reddit", "com.reddit.frontpage"))
        }
    }

    @Test fun wrappedChildScopeAndLinkStillReachTheApp() {
        for (indent in listOf("", " ", "    ", "\t", "      ")) {
            val child = "    - **[Facebook /\n${indent}YouTube](url):** fixed"
            val notes = "- **Reddit:** parent\n$child"
            assertEquals(listOf("- **[Facebook /\n${indent.drop(4)}YouTube](url):** fixed"),
                youtubeReleases(notes).map { it.description }, notes)
        }
    }

    @Test fun commentedGapKeepsAppliedPatchesSeparate() {
        for (gap in listOf("<!-- draft -->", "<!-- a --><!-- b -->")) {
            for (pair in listOf("`Hide ads`$gap`Other`", "``Other``$gap`Hide ads`")) {
                val item = "- Updated $pair"
                val visible = item.replace(gap, " ")
                assertEquals(listOf(visible), youtubeReleases(item).map { it.description }, item)
                assertEquals(visible, match(item, patches = setOf("Other")))
                assertEquals(visible, item.defaultChangelogMarkdown(null))
                assertEquals("", match(item, patches = setOf("Hide ads``Other", "Other```Hide ads")))
            }
        }
    }

    @Test fun escapedFirstTickStillAllowsPatchAndShippedEvidence() {
        val shipped = "- **YouTube:** shipped"
        val notes = "- Document \\``literal <!--`\n$shipped"
        assertEquals(listOf(shipped), youtubeReleases(notes).map { it.description })
        assertEquals(notes, notes.defaultChangelogMarkdown(null))
        for (count in 0..4) {
            val prefix = "\\".repeat(count) + if (count % 2 == 1) "`" else ""
            val item = "- Updated $prefix`Hide ads`"
            assertEquals(listOf(item), youtubeReleases(item).map { it.description }, item)
            val linked = "- Updated [$prefix`Hide ads`](path)"
            assertEquals(linked, match(linked))
        }
    }

    @Test fun escapedOuterRunShieldsQuotedExamples() {
        val example = "- Example \\```sample `Hide ads` here``"
        assertEquals(emptyList(), youtubeReleases(example))
    }

    @Test fun commentAndEscapeControlsCannotInventPatchEvidence() {
        for (item in listOf("- `Hide`<!-- -->`ads`", "- <!-- `Hide ads` -->`Other`",
            "- **Reddit:** `Hide ads`<!-- -->`Other`", "- \\`Hide ads`", "- `Hide ads\\`")) {
            assertEquals(emptyList(), youtubeReleases(item), item)
        }
        val literal = "- `Hide ads\\`"
        assertEquals(literal, match(literal, patches = setOf("Hide ads\\")))
    }

    @Test fun adjacentCodeLabelsKeepEachAppliedPatch() {
        for (pair in listOf("[`Hide ads`](a)[`Other`](b)", "[`Other`](a)[`Hide ads`](b)",
            "[``Other``](a)[`Hide ads`](b)", "[`Hide ads`](a)`Other`", "`Other`[`Hide ads`](b)")) {
            val item = "- Updated $pair"
            assertEquals(listOf(item), youtubeReleases(item).map { it.description }, item)
            assertEquals(item, match(item, patches = setOf("Other")))
            assertEquals("", match(item, patches = setOf("Hide ads``Other", "Other``Hide ads")))
        }
    }

    @Test fun adjacentLabelsCannotInventAppliedPatchEvidence() {
        for (item in listOf("- [Hide](a)[ ads](b)", "- [`Hide`](a)[`ads`](b)",
            "- [`Other`](a)[docs](b '`Hide ads`')", "- **Reddit:** [`Hide ads`](a)[`Other`](b)")) {
            assertEquals(emptyList(), youtubeReleases(item), item)
        }
    }

    @Test fun dedentStopsAtTheNearestEnclosingItem() {
        val parent = "* **Reddit:** parent"
        val child = "  - **YouTube:** child"
        val deep = "\t\t- **Facebook:** deep"
        val detail = "\tchild detail"
        val notes = "$parent\n$child\n$deep\n$detail".sanitizePatchChangelogMarkdown()
        assertEquals("$child\n\n$detail", match(notes))
        assertEquals(deep.trimStart(), match(notes, "Facebook", "com.facebook.katana"))
        assertEquals(parent, match(notes, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun exactQuotedAppliedPatchSurvivesLongerPeerNameMasking() {
        val patch = "Hide YouTube Music button"
        val first = "* **YouTube:** fixed"
        val second = "* updated `$patch`"
        val notes = "$first\n$second"
        assertEquals(notes, match(notes, patches = setOf(patch)))
        assertEquals(first, match(notes, patches = setOf("Hide YouTube Music")))
    }

    @Test fun visibleQuotedPatchInLinkLabelMatchesEvenWithUncachedPeer() {
        val subject = AppChangelogSubject("com.google.android.youtube", setOf("YouTube"),
            setOf("Hide YouTube Music button"), setOf("com.google.android.apps.youtube.music"))
        val keep = "* changed `Other` and [`hide youtube music button`](https://example.test/changes)"
        val peer = "* fix YouTube Music playback"
        assertEquals(keep, "$peer\n$keep".appChangelogMarkdown(subject))
    }

    @Test fun quotedPatchCannotOverridePeerScopeOrMatchHiddenTargetsAndPlainText() {
        val patch = "Hide YouTube Music button"
        val keep = "* fix YouTube playback"
        val skip = listOf(
            "* **YouTube Music:** updated `$patch`",
            "* **Reddit:** updated `$patch`",
            "* [changes](https://example.test/patch \"`$patch`\")",
            "* updated $patch",
            "* updated `$patch settings`",
            "* fixed YouTube Music",
        )
        assertEquals(keep, match((skip + keep).joinToString("\n"), patches = setOf(patch)))
    }

    @Test fun wrappedLinkTargetsCannotSupplyPatchReleases() {
        val subject = AppChangelogSubject("com.google.android.youtube", setOf("YouTube"), setOf("Hide ads"), emptySet())
        val real = "- **YouTube:** real"
        for (hidden in listOf(
            "- [docs](https://example.test/YouTube\n  \"guide\")",
            "- [docs](\n  <https://example.test/YouTube>\n  'guide'\n  )",
            "- [docs](path_(one) \"`Hide ads`\n  guide\")",
            "- [docs](path (YouTube\n  guide))",
        )) {
            val entry = PatchBundleChangelogEntry("2.0", hidden)
            assertEquals(emptyList(), relevantPatchReleases(listOf(entry), "1.0", "2.0", subject), hidden)
            assertEquals(real, match("$hidden\n- unrelated\n$real"))
        }
    }

    @Test fun wrappedLinkLabelsAndScopesUseOnlyVisibleText() {
        val target = "https://example.test/YouTube\n  \"guide\")"
        val peer = "- **[Reddit]($target:** updated `Hide ads`"
        assertEquals("", match(peer))
        assertEquals(peer, match(peer, "Reddit", "com.reddit.frontpage"))
        for (item in listOf("- [YouTube]($target", "- [`Hide ads`](\n  path)", "- [docs](path\n  'guide') fixes YouTube")) {
            assertEquals(item, match("$item\n- unrelated"))
        }
    }

    @Test fun lazyLinkContinuationsStopAtTheClosingLine() {
        val hidden = "- [docs](https://example.test/YouTube\n'guide')"
        val visible = "- [YouTube](\npath\n'guide')"
        val tail = "plain paragraph\n- unrelated"
        assertEquals("", match("$hidden\n$tail"))
        assertEquals(visible, match("$visible\n$tail"))
        assertEquals("", match("- [docs](path)\n  unrelated YouTube"))
        val malformed = "- [docs](<YouTube\n  path>)"
        assertEquals(malformed, match(malformed))
        val broken = "- [docs](YouTube\n  \"unterminated\n".repeat(5_000).trimEnd()
        assertEquals(broken, match(broken))
    }

    @Test fun incompleteWrappedLinksStopAtItemAndFenceBoundaries() {
        val broken = "- [docs](YouTube\n  \"unfinished"
        val real = "- **YouTube:** real"
        for (boundary in listOf("- unrelated\n  end\")", "\n    end\")", "  ```\n  end\")\n  - YouTube sample\n  ```")) {
            assertEquals("$broken\n$real", match("$broken\n$boundary\n$real"))
        }
    }

    @Test fun balancedLinkDestinationsCannotSupplyAppMentions() {
        val keep = "* **YouTube:** fixed"
        val hidden = listOf(
            "* [docs](https://example.test/Foo_(bar)/YouTube)",
            "* [one](https://example.test/a(b(c)d)/YouTube) [two](more)",
            "* [docs](https://example.test/a\\)/YouTube)",
            "* [docs](<https://example.test/a)/YouTube>)",
        )
        for (line in hidden) assertEquals(keep, match("$keep\n$line"), line)
    }

    @Test fun linkTitlesCannotSupplyQuotedPatchesOrAppMentions() {
        for (target in listOf(
            "path_(one) \"`Hide ads`\"",
            "path \"note ) `Hide ads`\"",
            "path 'note ) YouTube'",
            "path \"escaped \\\" quote ) YouTube\"",
            "path (note \\) YouTube)",
        )) {
            assertEquals("", match("* [docs]($target)"), target)
        }
    }

    @Test fun linkLabelsAndTrailingProseRemainVisibleAfterBalancedTargets() {
        val notes = listOf(
            "* [YouTube](path_(one))",
            "* [`Hide ads`](path_(one) \"title ) text\")",
            "* [docs](path_(one)) fixes YouTube",
            "* [docs](path_(one) 'title') updated `Hide ads`",
            "* [one](a(b)) and [YouTube](c(d))",
        ).joinToString("\n")
        assertEquals(notes, match(notes))
    }

    @Test fun malformedAndEscapedLinkSyntaxDoesNotHideVisibleText() {
        for (line in listOf(
            "* [docs](path_(YouTube)",
            "* [docs](path \"unterminated YouTube)",
            "* orphan ](YouTube)",
            "* \\[literal](YouTube)",
            "* [literal\\](YouTube)",
            "* [docs](not a link YouTube)",
        )) assertEquals(line, match(line), line)
    }

    @Test fun linkedPeerScopeOutranksAppliedPatchAndBodyMention() {
        val keep = "* **YouTube:** fixed"
        val peer = "* **[Reddit](https://example.test):** updated `Hide ads`"
        val more = "* **[Reddit](https://example.test/YouTube) - Hide ads**: mentions YouTube"
        val notes = "$keep\n$peer\n$more"
        assertEquals(keep, match(notes))
        assertEquals("$peer\n$more", match(notes, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun linkedSharedScopeMatchesPackageAliasesWithoutChangingMarkdown() {
        val shared = "* **[YouTube](https://example.test/a_(b)) / [Reddit](https://example.test/r):** shared"
        val player = AppChangelogSubject("com.google.android.youtube", setOf("My Player"), emptySet(), setOf("Reddit"))
        val forum = AppChangelogSubject("com.reddit.frontpage", setOf("Forum"), emptySet(), setOf("YouTube"))
        assertEquals(shared, shared.appChangelogMarkdown(player))
        assertEquals(shared, shared.appChangelogMarkdown(forum))
        assertEquals("", match(shared, "Facebook", "com.facebook.katana"))
    }

    @Test fun nestedLinkedScopeOverridesItsParentInBothDirections() {
        val parent = "* **YouTube:** parent"
        val peer = "    - **[Reddit](https://example.test):** child\n      details"
        val shared = "    - **[YouTube](https://example.test) / [Reddit](https://example.test/r):** both"
        val notes = "$parent\n$peer\n$shared".sanitizePatchChangelogMarkdown()
        assertEquals("$parent\n$shared", match(notes))
        assertEquals("$peer\n$shared".trimIndent(), match(notes, "Reddit", "com.reddit.frontpage"))
        assertEquals("", match(notes, "Facebook", "com.facebook.katana"))
    }

    @Test fun linkAroundBoldPeerScopeStillExcludesAppliedPatchMentions() {
        val keep = "* **YouTube:** fixed"
        val peers = listOf(
            "* [**Reddit:**](https://example.test/r) updated `Hide ads`",
            "* [**Reddit**](https://example.test/r_(one)): updated `Hide ads`",
            "* [**Reddit:**](r)[details](d) YouTube",
        ).joinToString("\n")
        val notes = "$keep\n$peers"
        assertEquals(keep, match(notes))
        assertEquals(peers, match(notes, "Reddit", "com.reddit.frontpage"))
    }

    @Test fun nestedLinksAroundSharedScopesOverrideExcludedParent() {
        val parent = "* **Facebook:** parent"
        val children = listOf(
            "    - [**YouTube / Reddit:**](https://example.test/r) both",
            "    - [**YouTube/Reddit**](r): both",
            "    - **[YouTube](y)/[Reddit](r):** both",
        ).joinToString("\n")
        val notes = "$parent\n$children"
        assertEquals(children.trimIndent(), match(notes))
        assertEquals(children.trimIndent(), match(notes, "Reddit", "com.reddit.frontpage"))
        assertEquals(parent, match(notes, "Facebook", "com.facebook.katana"))
    }

    @Test fun adjacentVisibleLabelsDoNotIntroduceWordBoundaries() {
        val keep = "* [You](one)[Tube](two) playback"
        val skip = "* [YouTube](one)[Player](two) only"
        assertEquals(keep, match("$keep\n$skip"))
    }

    @Test fun literalAndMalformedBracketsCannotBecomePeerScopes() {
        val notes = listOf(
            "* [**Reddit:**] updated `Hide ads` [docs](url)",
            "* [**Reddit:**](unclosed updated `Hide ads`",
            "* [**Reddit:**](invalid target) updated `Hide ads`",
            "* [[**Reddit:**](url)] updated `Hide ads`",
            "* \\[**Reddit:**](url) updated `Hide ads`",
            "* [**Reddit:**\\](url) updated `Hide ads`",
        ).joinToString("\n")
        assertEquals(notes, match(notes))
        val literal = "* [`Hide [ads]`](url) updated"
        assertEquals(literal, match(literal, patches = setOf("Hide [ads]")))
    }
}
