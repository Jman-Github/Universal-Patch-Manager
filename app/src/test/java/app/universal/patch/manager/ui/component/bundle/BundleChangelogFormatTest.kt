package app.universal.patch.manager.ui.component.bundle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BundleChangelogFormatTest {
    @Test fun shortUnderlineEndsCodeBeforeDraft() {
        for ((prefix, line) in listOf("- **Reddit:** " to "  --", "" to "--", "10. " to "    --", "> " to "> --")) {
            val visible = "${prefix}document `literal"
            val notes = "$visible <!--\n$line\n${line.substringBefore("--")}example`\n- **YouTube:** unpublished change\n-->"
            assertEquals(visible, notes.defaultChangelogMarkdown(null).trimEnd(), notes)
            assertEquals(visible, notes.sanitizePatchChangelogMarkdown().trimEnd(), notes)
        }
    }

    @Test fun shortUnderlineEndsLinkTitleBeforeDraft() {
        val visible = "- [docs](url \"test"
        val notes = "$visible <!--\n  --\n  example\")\n- **YouTube:** unpublished change\n-->"
        assertEquals(visible, notes.defaultChangelogMarkdown(null).trimEnd())
        assertEquals(visible, notes.sanitizePatchChangelogMarkdown().trimEnd())
    }

    @Test fun markerCodeWithoutDefinitionsKeepsLiteralComment() {
        val notes = "-     <!-- literal\n- **Reddit:** shipped"
        assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
    }

    @Test fun codeAfterDefinitionPreservesLiteralLinks() {
        val notes = "- [id]: /url\n      - [[docs](path)]\n- **Reddit:** shipped"
        assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
    }

    @Test fun codeAfterHeadingPreservesLiteralMarkup() {
        val code = "- ### Example\n      - <!-- literal\n      - [[docs](path)]"
        val shipped = "- **Reddit:** shipped"
        assertEquals("$code\n\n$shipped", "$code\n<!-- draft -->\n$shipped".sanitizePatchChangelogMarkdown())
    }

    @Test fun looseCodeKeepsLiteralCommentsAndLinks() {
        for ((item, indent) in listOf("10. Intro" to "\t\t", "- Intro" to "      ", "- Parent\n  - Intro" to "        ")) {
            for (prefix in listOf("", "${indent}Example:\n")) {
                val code = "$item\n\n$prefix$indent- <!-- literal\n$indent- [[docs](path)]"
                val shipped = "- **Reddit:** shipped"
                assertEquals("$code\n\n$shipped", "$code\n<!-- draft -->\n$shipped".sanitizePatchChangelogMarkdown())
            }
        }
    }

    @Test fun deepOpenParagraphStillHidesDraft() {
        val notes = "10. Intro\n        continued <!-- draft\n- **YouTube:** hidden\n-->"
        assertEquals(notes.substringBefore("<!--").trimEnd(), notes.sanitizePatchChangelogMarkdown().trimEnd())
    }

    @Test
    fun listCodeContinuationPreservesLiteralMarkup() {
        val example = "-     Example:\n      - <!-- literal\n      - [[docs](path)]"
        val shipped = "- **Reddit:** shipped"
        val notes = "$example\n<!-- draft -->\n$shipped"
        assertEquals("$example\n\n$shipped", notes.sanitizePatchChangelogMarkdown())
    }

    @Test
    fun quotedDeepWrapDoesNotShieldDraftComment() {
        for ((intro, prefix) in listOf("> Intro" to "> ", "> > Intro" to "> > ", "> 10. Intro" to ">     ")) {
            for (wrap in listOf("continued", "~~~", "> extra", "- child", "continued\n$prefix    again")) {
                val notes = "$intro\n$prefix    $wrap\n${prefix}[guide]: /docs \"syntax <!--\"\n- **YouTube:** draft\n-->"
                assertEquals(notes.substringBefore("<!--").trimEnd(), notes.sanitizePatchChangelogMarkdown().trimEnd())
                assertEquals(emptyMap(), notes.changelogReferences())
            }
        }
    }

    @Test
    fun deepGreaterThanDoesNotShieldDraftComment() {
        for (prefix in listOf("Intro\n    ", "Intro\n\t", "- Intro\n      ", "10. Intro\n        ")) {
            val notes = "$prefix>     <!-- draft\n- **YouTube:** hidden\n-->"
            assertEquals("$prefix>", notes.sanitizePatchChangelogMarkdown().trimEnd())
        }
    }

    @Test
    fun deepGreaterThanKeepsWrappedCodeInline() {
        for (prefix in listOf("Intro\n    ", "Intro\n\t", "- Intro\n      ", "10. Intro\n        ")) {
            val notes = "$prefix> Use `literal <!--\n    token`\n\n- **YouTube:** shipped"
            assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
        }
    }

    @Test
    fun genuineQuoteAndIndentedCodePreserveLiteralComments() {
        for (prefix in listOf("Intro\n   ", "Intro\n\n    ", "- Intro\n     ", "10. Intro\n       ")) {
            val notes = "$prefix>     <!-- literal\n\n- **YouTube:** shipped"
            assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
        }
    }

    @Test
    fun continuedQuotedListFencePreservesFullNotes() {
        for ((first, next) in listOf(
            "> 10. Example" to ">     ", "> - Example" to ">     ", "> > 10. Example" to "> >     ",
            "- > 10. Example" to "  >     ", "> 10. > Example" to ">     > ",
        )) assertFullNotesAfterQuote("$first\n${next}~~~html\n$next<!--\n${next}~~~")
    }

    @Test
    fun continuedQuotedListDefinitionProtectsTitle() {
        val prefix = "> 10. Example\n>\n>     "
        assertFullNotesAfterQuote("$prefix[guide]:\n>     /docs 'syntax\n>     <!--'")
        val notes = prefix + "[guide]: /docs\n>     ".repeat(4096) + "[last]: /end"
        assertEquals(mapOf("guide" to "/docs", "last" to "/end"), notes.changelogReferences())
    }

    @Test
    fun continuedQuotedListStopsAtSiblingOrDedent() {
        for (boundary in listOf("> 11. peer", "> peer", "- peer")) {
            val prefix = "> 10. Example\n>     ~~~html\n$boundary "
            val notes = "$prefix<!-- draft\n- **YouTube:** draft"
            assertEquals(prefix.trimEnd(), notes.sanitizePatchChangelogMarkdown().trimEnd())
        }
    }

    @Test
    fun quotedListParentFenceProtectsCommentAfterChild() {
        assertFullNotesAfterQuote("> 10. Example\n>     - Child\n>     ~~~html\n>     <!--\n>     ~~~")
    }

    @Test
    fun wrappedQuoteLinkTitlePreservesFullNotes() {
        for ((first, next) in listOf(
            "> " to "> ", "> > " to ">>", "> - " to ">   ", "10. > " to "    > ",
            "> - > " to ">   > ", "> 10. Example\n>     " to ">     ",
        )) {
            assertFullNotesAfterQuote("${first}[docs](path\n$next\"syntax <!--\")")
            assertFullNotesAfterQuote("${first}[docs](\n${next}<path> 'syntax <!--'\n$next)")
        }
    }

    @Test
    fun malformedQuoteLinksCannotProtectDrafts() {
        for (end in listOf("", "\"", "\" junk)", "\"\n>\n> )", "\"\n> - )", "\"\n> > )", "\"\n)")) {
            val prefix = "> [docs](path\n> \"syntax "
            val notes = "$prefix<!--$end\n\n- **YouTube:** draft"
            assertEquals(prefix.trimEnd(), notes.sanitizePatchChangelogMarkdown().trimEnd(), end)
        }
    }

    @Test
    fun wrappedQuoteLinkResumesRemovingCommentsAtRawOffset() {
        val link = "> [docs](path\n> \"syntax <!--\")"
        assertEquals("$link after", "$link<!-- draft --> after".sanitizePatchChangelogMarkdown())
    }

    @Test
    fun manyWrappedQuoteLinkCandidatesStayBounded() {
        val candidates = "> [docs](path\n> not a title\n".repeat(4096)
        assertFullNotesAfterQuote(candidates + "> [docs](path\n> \"syntax <!--\")")
    }

    @Test
    fun lazyQuoteCodePreservesFullNotes() {
        for (wrap in listOf("  token`", "  lazy\n  >   token`", "      token`", "      > token`")) {
            assertFullNotesAfterQuote("- Changes\n  > - Use `<!--\n$wrap")
        }
    }

    @Test
    fun lazyQuoteTitlesPreserveFullNotes() {
        for (link in listOf(
            "[docs](path\n  \"syntax <!--\")", "[docs](path \"syntax <!--\n  token\")",
            "[docs](path\n  \"syntax <!--\"\n  >   )",
        )) assertFullNotesAfterQuote("- Changes\n  > - $link")
    }

    @Test
    fun wrappedQuoteCodePreservesFullNotes() {
        for (example in listOf(
            "> Use `<!--\n> token`", "> > Use ``<!--\n>> token``", "> - Use `<!--\n>   token`",
            "10. > Use `<!--\n    > token`", "> - > Use `<!--\n>   > token`",
            "> Use `<!--\n>     token`", "> Use `<!--\n> token\n> end`",
        )) assertFullNotesAfterQuote(example)
    }

    @Test
    fun indentedQuoteCodePreservesFullNotes() {
        for (example in listOf(
            ">     <!--", "> >     <!--", "> -     <!--", "- >     <!--", "> - >     <!--",
            "> text\n>\n>     <!--", "> - text\n>\n>       <!--", ">     example\n>     <!--",
        )) assertFullNotesAfterQuote(example)
    }

    private fun assertFullNotesAfterQuote(example: String) {
        val notes = "$example\n\n- **YouTube:** shipped"
        assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
        assertEquals(notes, notes.defaultChangelogMarkdown(null))
    }

    @Test
    fun quotedProseCannotBorrowCodeAcrossBlocks() {
        for (boundary in listOf(">", "> # title", "> ---", "> - peer", "> > nested", "> ~~~", "")) {
            val notes = "> Use `<!-- draft\n$boundary\n> token`\n\n- **YouTube:** draft"
            assertEquals("> Use `", notes.sanitizePatchChangelogMarkdown().trimEnd(), boundary)
        }
        for (prefix in listOf(">    ", "> -    ", "> text\n>     ", "> - text\n>     ", "> > text\n>>     ")) {
            val notes = "$prefix<!-- draft\n- **YouTube:** draft"
            assertEquals(prefix.trimEnd(), notes.defaultChangelogMarkdown(null).trimEnd())
        }
    }

    @Test
    fun deepQuoteCodeUsesIterativePrefixScan() {
        val prefix = "> ".repeat(4096)
        assertFullNotesAfterQuote("${prefix}Use `<!--\n${prefix}token`")
    }

    @Test
    fun quoteAfterListResolvesItsOwnParagraph() {
        for (prefix in listOf("- peer\n\n", "10. peer\n", "- peer\n  - nested\n")) {
            assertFullNotesAfterQuote("$prefix> Use `<!--\n> token`")
        }
    }

    @Test
    fun quotedListDraftsStopAtSiblingAndDedent() {
        for (next in listOf("> - sibling`", ">   - child`", "> > nested`", ">   # title`", "- next`")) {
            val notes = "> - Use `<!-- draft\n$next\n\n- **YouTube:** draft"
            assertEquals("> - Use `", notes.sanitizePatchChangelogMarkdown().trimEnd(), next)
        }
        val draft = "> - item\n>\n>     <!-- draft\n- **YouTube:** draft"
        assertEquals("> - item\n>\n>", draft.sanitizePatchChangelogMarkdown().trimEnd())
    }

    @Test
    fun listDefinitionTitlesStayLiteralInFullNotes() {
        for (definition in listOf(
            "    [guide]: /docs \"syntax <!--\"", "    [guide]:\n    /docs\n    'syntax\n    <!--'",
            "    > [guide]: /docs (syntax <!--)", "    - [guide]: /docs\n      \"syntax <!--\"",
        )) {
            val notes = "10. See [guide]\n\n$definition\n\n11. **YouTube:** shipped"
            assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
            assertEquals(notes, notes.defaultChangelogMarkdown(null))
        }
    }

    @Test
    fun consecutiveListDefinitionsKeepTheirContainer() {
        val notes = "10. See [guide]\n\n" + "    [guide]: /first\n".repeat(4096) + "    [last]: /end"
        assertEquals(mapOf("guide" to "/first", "last" to "/end"), notes.changelogReferences())
    }

    @Test
    fun quoteDefinitionTitlesKeepLiteralComments() {
        for (definition in listOf(
            "> [guide]: /docs \"syntax <!--\"", "> [my\n> guide]:\n> /docs 'syntax\n> <!--'",
            "> > [guide]: /docs (syntax <!--)", "> - [guide]: /docs \"syntax <!--\"",
        )) {
            val notes = "$definition\n\n- **YouTube:** shipped"
            assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
            assertEquals(notes, notes.defaultChangelogMarkdown(null))
        }
    }

    @Test
    fun multilineDefinitionTitlesPreserveFullNotes() {
        for (definition in listOf(
            "[guide]: /docs \"syntax\n  <!-- literal\"",
            "[guide]:\n  /docs 'first\n  escaped \\'\n  <!-- literal'",
            "[guide]: <docs>\n  (first\n  <!-- literal)",
        )) {
            val notes = "$definition\n\n- **YouTube:** shipped"
            assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
            assertEquals(notes, notes.defaultChangelogMarkdown(null))
        }
    }

    @Test
    fun brokenMultilineTitlesDoNotShieldRealComments() {
        for (prefix in listOf("[guide]: /docs \"first\n\n", "[guide]: /docs \"first\n  ")) {
            val notes = "$prefix<!-- hidden\" extra\n- **YouTube:** draft\n-->"
            assertEquals(prefix.trimEnd(), notes.sanitizePatchChangelogMarkdown().trimEnd())
            assertEquals(prefix.trimEnd(), notes.defaultChangelogMarkdown(null).trimEnd())
        }
    }

    @Test
    fun definitionTitlesKeepCommentLiteralsAndFollowingNotes() {
        for (definition in listOf(
            "[guide]: /docs \"syntax <!--\"", "[guide]:\n  /docs 'syntax <!--'", "[guide]: /docs\n  (syntax <!--)",
        )) {
            val notes = "$definition\n\n- **YouTube:** shipped"
            assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
            assertEquals(notes, notes.defaultChangelogMarkdown(null))
        }
    }

    @Test
    fun quotedListFencesKeepCommentLiteralsAndFollowingNotes() {
        for ((open, body) in listOf("> - " to ">   ", "> 1. " to ">    ", "> - > " to ">   > ")) {
            val notes = "${open}~~~html\n$body<!--\n$body~~~\n\n- **YouTube:** shipped"
            assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
            assertEquals(notes, notes.defaultChangelogMarkdown(null))
        }
    }

    @Test
    fun invalidTitlesAndQuotedListProseStillStripComments() {
        for (prefix in listOf("[guide]: /docs extra \"broken ", "> - example ", "paragraph\n[guide]: /docs \"syntax ")) {
            val notes = "$prefix<!--\"\n- **YouTube:** draft"
            assertEquals(prefix.trimEnd(), notes.sanitizePatchChangelogMarkdown().trimEnd())
        }
    }

    @Test
    fun quotedFencesKeepCommentLiteralsAndFollowingProse() {
        for (prefix in listOf("> ", ">>", "  > > ")) {
            for (fence in listOf("~~~", "```")) {
                val notes = "$prefix${fence}html\n$prefix<!--\n$prefix$fence\n\n- **YouTube:** shipped"
                assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
                assertEquals(notes, notes.defaultChangelogMarkdown(null))
            }
        }
    }

    @Test
    fun quotedProseStillStripsRealComments() {
        val notes = "> example <!--\n> ~~~html\n- **YouTube:** draft\n-->"
        assertEquals("> example", notes.sanitizePatchChangelogMarkdown().trimEnd())
    }

    @Test
    fun escapedTickLeavesTheRemainingRunAsAnOpener() {
        for (count in 0..4) {
            val prefix = "\\".repeat(count) + if (count % 2 == 1) "`" else ""
            for (ticks in listOf("`", "``")) {
                val notes = "- Document $prefix${ticks}literal <!--\\$ticks\n- **YouTube:** shipped"
                assertEquals(notes, notes.sanitizePatchChangelogMarkdown(), notes)
            }
        }
    }

    @Test
    fun escapedOrMismatchedOpenerCannotShieldADraft() {
        for (start in listOf("\\`", "\\\\``", "\\```")) {
            val visible = "- Document ${start}literal"
            val notes = "$visible<!--`\n- **YouTube:** hidden\n-->"
            assertEquals(visible, notes.sanitizePatchChangelogMarkdown().trimEnd(), notes)
        }
    }

    @Test
    fun parentDedentCannotCloseChildCodeOrLinkTitle() {
        for (prefix in listOf("- **Reddit:** parent\n    - ", "- parent\n    - child\n      ", "- - - ")) {
            for ((start, end) in listOf("`example" to "`", "[docs](path \"title" to "\")")) {
                val visible = "$prefix$start "
                val notes = "$visible<!-- draft\n  parent$end\n- **YouTube:** hidden\n-->"
                assertEquals(visible.trimEnd(), notes.sanitizePatchChangelogMarkdown().trimEnd(), notes)
                val wrapped = "$visible<!-- literal\n      child$end"
                assertEquals(wrapped, wrapped.sanitizePatchChangelogMarkdown())
            }
        }
    }

    @Test
    fun wrappedCodeUsesExactRunWidthAndResumesCommentRemoval() {
        val example = "10. document ``literal `\n    <!-- text -->\n    ` end``"
        val notes = example.replace("\n", "\r\n") + "<!-- draft --> visible"
        assertEquals("$example visible", notes.sanitizePatchChangelogMarkdown())
        val lazy = "- use `literal\n<!-- token`"
        assertEquals(lazy, lazy.sanitizePatchChangelogMarkdown())
    }

    @Test
    fun deepBlockSyntaxContinuesInlineCode() {
        for (prefix in listOf("- document", "- first\n  document", "- first\n      ## document")) {
            for (syntax in listOf("##", ">", "~~~")) {
                val notes = "$prefix `literal <!--\n      $syntax example`"
                assertEquals(notes, "$notes<!-- draft -->".sanitizePatchChangelogMarkdown())
            }
        }
    }

    @Test
    fun deepLinesContinueProseUntilABlockBoundary() {
        for (prefix in listOf("- shipped", "- shipped\n      first wrap", "shipped", "10. shipped")) {
            val visible = "$prefix\n        continuation"
            assertEquals(visible, "$visible<!-- draft\n- hidden\n-->".sanitizePatchChangelogMarkdown().trimEnd())
            val code = "$prefix\n\n        example<!-- literal -->"
            assertEquals(code, code.sanitizePatchChangelogMarkdown())
        }
    }

    @Test
    fun resumeCommentsOnDeepContinuationButNotInCodeBlocks() {
        val example = "- use ``literal\n      <!-- token ` -->\n      end``"
        assertEquals("$example visible", "$example<!-- draft --> visible".sanitizePatchChangelogMarkdown())
        val blocks = "- use `literal`\n\n      token`<!-- indented -->\n\n~~~\ntoken`<!-- fenced -->\n~~~"
        assertEquals(blocks, blocks.sanitizePatchChangelogMarkdown())
    }

    @Test
    fun unmatchedCodeCannotProtectDraftAcrossBlocks() {
        val prefix = "- document `literal "
        for (tail in listOf("token``", "\n  token`", "- sibling`", "  1. child`", "  ## heading`",
            "  > quote`", "  ---\n  token`", "  ~~~md\n  token`", "  ```\n  token`")) {
            val notes = "$prefix<!-- draft\n$tail\n- hidden\n-->\n- visible"
            assertEquals(listOf(prefix, "- visible"), notes.withoutChangelogComments().lines().filterNot { it.isBlank() }, tail)
        }
    }

    @org.junit.Test(timeout = 5_000)
    fun manyWrappedCodeSpansStayBounded() {
        val paragraph = "use `literal <!--\n  token`\n".repeat(20_000)
        assertEquals(paragraph, paragraph.withoutChangelogComments())
    }

    @Test
    fun commentsRespectCodeAndEscapedOpeners() {
        val literal = "`<!-- a -->` and `` ` <!-- b --> ` `` and \\<!-- literal -->"
        val sample = "```html\n<!-- example -->\n```\n\n    <!-- indented -->"
        val notes = "$literal<!-- removed -->\n$sample\n<!-- <summary>hidden</summary> -->"
        assertEquals("$literal\n$sample", notes.sanitizePatchChangelogMarkdown().trimEnd())
    }

    @Test
    fun openingFenceInfoKeepsLiteralComments() {
        for (fence in listOf("~~~", "```")) {
            for (marker in listOf("", "- ", "1. - ")) {
                val pad = " ".repeat(marker.length)
                for (title in listOf("<!--", "<!-- literal -->")) {
                    val example = "$marker${fence}html title=\"$title\"\n$pad-->\n$pad$fence"
                    val notes = "$example\n- **YouTube:** shipped fix"
                    assertEquals(notes, notes.sanitizePatchChangelogMarkdown(), notes)
                }
            }
        }
    }

    @Test
    fun compactListFenceKeepsItsInfoString() {
        val notes = "   - examples\n    - ~~~html title=\"<!--\"\n      -->\n      ~~~\n- **YouTube:** shipped fix"
        assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
    }

    @Test
    fun inlineFenceLikeTextStillAllowsProseComments() {
        for (prefix in listOf("- use ~~~html", "- use ```html```", "```html `invalid`", "- prose\n      ~~~html")) {
            val notes = "$prefix<!-- draft --> continues"
            assertEquals("$prefix continues", notes.withoutChangelogComments(), notes)
        }
    }

    @Test
    fun multilineCommentsDoNotTurnHiddenFencesIntoCode() {
        val notes = "before<!-- draft\r\n```\r\n\r\n-->after<!-- tail"
        assertEquals(listOf("before", "after"), notes.sanitizePatchChangelogMarkdown().lines().filterNot { it.isBlank() })
    }

    @org.junit.Test(timeout = 5_000)
    fun manyCommentsAndUnclosedOpenersStayBounded() {
        val notes = "a<!--x-->".repeat(40_000) + "b" + "<!--".repeat(60_000)
        val clean = notes.sanitizePatchChangelogMarkdown()
        assertEquals(80_001, clean.length)
        assertEquals("a ".repeat(40_000) + "b", clean)
    }

    @org.junit.Test(timeout = 2_000)
    fun longWhitespaceWithoutClosingDetailsStaysLiteral() {
        val body = " ".repeat(65_536) + "x"
        assertEquals("\n$body", "<details>\n$body".sanitizePatchChangelogMarkdown())
    }

    @Test
    fun disclosureWhitespaceIsRemovedOnlyAroundMatchedTags() {
        val cases = mapOf(
            "  <DETAILS open> \tNotes \t</DeTaiLs>\t " to "Notes",
            "<details> \t</details>" to "",
            "Notes \t</details> more" to "Notes \t</details> more",
            "Notes </details> \t</details>" to "Notes </details>",
            "<details> <summary>Title</summary> \t</details>" to "\n**Title**\n"
        )
        for ((source, expected) in cases) {
            assertEquals(expected, source.sanitizePatchChangelogMarkdown(), source)
        }
    }

    @org.junit.Test(timeout = 2_000)
    fun longUnclosedBracketRunsStayLiteral() {
        for (notes in listOf("[".repeat(65_536), "[[a](".repeat(12_000) + ")x")) {
            assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
        }
    }

    @Test
    fun doubleBracketLinksKeepLeftmostNonOverlappingMatches() {
        val cases = mapOf(
            "[[a](x)][[b](y)]" to "[\\[a\\]](x)[\\[b\\]](y)",
            "[[a[[b](x)]" to "[\\[a[[b\\]](x)",
            "[[a]([[b](x)]" to "[\\[a\\]]([[b](x)",
            "[[a](bad)x[[b](y)]" to "[[a](bad)x[\\[b\\]](y)",
            "[[](x)][[a]()][[b](y)]" to "[[](x)][[a]()][\\[b\\]](y)",
            "[[a\nb](x\ny)]" to "[\\[a\nb\\]](x\ny)"
        )
        for ((source, expected) in cases) {
            assertEquals(expected, source.sanitizePatchChangelogMarkdown(), source)
        }
    }

    @org.junit.Test(timeout = 10_000)
    fun longShallowListStaysUnchanged() {
        val notes = "- item\n".repeat(100_000)
        assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
    }

    @org.junit.Test(timeout = 10_000)
    fun shallowTailInvalidatesOnlyPrecedingIndentedItems() {
        val prefix = "    - item\n".repeat(100_000) + "heading\n"
        val notes = prefix + "    - valid\n      child"
        assertEquals(prefix + "- valid\n  child", notes.sanitizePatchChangelogMarkdown())
    }

    @Test
    fun thematicBreaksStopMarkerChainsAndReleaseStandaloneLists() {
        for (rule in listOf("* * *", "- - -", "_ _ _", "*\t**  ", "-- -", "___")) {
            assertEquals(false, rule.startsWithListItemMarker(), rule)
            val nested = "1. + $rule"
            assertEquals(rule, nested.drop(nested.scanChangelogMarkers(0) { _, _ -> }), rule)
            assertEquals("$rule\n- standalone", "$rule\n    - standalone".sanitizePatchChangelogMarkdown())
        }
        for (items in listOf("- -", "* * * text", "* - *", "+ + +")) {
            assertTrue(items.startsWithListItemMarker(), items)
        }
    }

    @Test
    fun normalizeStandaloneListsAfterShortOrderedItemBreaks() {
        for (boundary in listOf("  ## Heading", "\n  new paragraph", "   > quote", "  ---")) {
            val prefix = "10. Example\n$boundary"
            assertEquals("$prefix\n- standalone", "$prefix\n    - standalone".sanitizePatchChangelogMarkdown())
        }
    }

    @Test
    fun lazyWrapKeepsChildIndentAfterDisclosureExpansion() {
        val list = "10. Example\nwrapped\n    - child"
        assertEquals(list, list.sanitizePatchChangelogMarkdown())
        val heading = "<summary>Changes</summary>"
        val notes = "$heading\n$list"
        assertEquals("\n**Changes**\n\n$list", notes.sanitizePatchChangelogMarkdown())
        val separate = "10. Example\n\nnew paragraph\n    - standalone"
        assertEquals(separate.replace("    -", "-"), separate.sanitizePatchChangelogMarkdown())
    }

    @Test
    fun wrappedParagraphProtectsOnlyFencedLinks() {
        val example = "10. Example\n  wrapped\n    ~~~md\n    - [[sample](url)]\n    ~~~"
        assertEquals("$example\n- [\\[real\\]](url)", "$example\n- [[real](url)]".sanitizePatchChangelogMarkdown())
    }

    @Test
    fun flushLeftTextWithoutABlankContinuesTheListParagraph() {
        // The same text after a blank is a new paragraph (see the break cases below).
        val notes = "10. Example\nnew paragraph\n      ~~~md\n      [[real](url)]\n      ~~~"
        assertEquals(notes, notes.sanitizePatchChangelogMarkdown())
    }

    @Test
    fun breaksAndSiblingsDoNotReuseThePreviousContentColumn() {
        for (prefix in listOf("10. Example\n\n  new paragraph", "10. Example\n  ## Heading",
            "10. Example\n  wrapped\n- sibling", "10.\n  not a continuation", "10. Example\n\nnew paragraph")) {
            val notes = "$prefix\n      ~~~md\n      [[real](url)]\n      ~~~"
            assertEquals(notes.replace("[[real](url)]", "[\\[real\\]](url)"), notes.sanitizePatchChangelogMarkdown())
        }
    }

    @Test
    fun emptyListMarkersProtectIndentedExamplesButNotFollowingLinks() {
        for (marker in listOf("10.", "10)", "  *", "- +", "10.  ")) {
            val example = "$marker\n    ~~~md\n    - [[sample](url)]\n    ~~~"
            val full = "$example\n\n- [[real](url)]"
            assertEquals("$example\n\n- [\\[real\\]](url)", full.sanitizePatchChangelogMarkdown())
        }
    }

    @Test
    fun consecutiveMarkersProtectLinksUntilTheRealCloser() {
        val code = "- 2) * ~~~md\n       - ~~~\n       - [[sample](url)]\n       ~~~"
        val real = "       - [[real](url)]"
        assertEquals("$code\n       - [\\[real\\]](url)", "$code\n$real".sanitizePatchChangelogMarkdown())
    }

    @Test
    fun onlySanitizesProseAfterMarkerFences() {
        for (marker in listOf("- ", "1) ", "  * ")) {
            for (fence in listOf("```", "~~~")) {
                val pad = " ".repeat(marker.length)
                val example = "$marker${fence}md\n$pad- [[sample](url)]\n$pad$fence"
                val real = "- [[real](url)]"
                assertEquals("$example\n${real.sanitizePatchChangelogMarkdown()}",
                    "$example\n$real".sanitizePatchChangelogMarkdown())
            }
        }
    }

    @Test
    fun preservesExamplesInsideListFences() {
        val source = "10. Example\n    ```md\n    - [[label](url)]\n    ```\n    - real"
        assertEquals(source, source.sanitizePatchChangelogMarkdown())
    }

    @Test
    fun exposesDisclosureSummaryAndAllReleaseNotes() {
        val source = """
            <details>
            <summary>Full changelog</summary>

            - First change
            - Last change
            </details>
        """.trimIndent()
        val result = source.sanitizePatchChangelogMarkdown()
        assertTrue("**Full changelog**" in result)
        assertTrue("- First change" in result)
        assertTrue("- Last change" in result)
        assertTrue("<details>" !in result)
        assertTrue("</details>" !in result)
    }

    @Test
    fun preservesHtmlExamplesInFencedCode() {
        val source = "~~~html\n<details>\n<summary>Example</summary>\n</details>\n~~~"
        assertEquals(source, source.sanitizePatchChangelogMarkdown())
    }

    @Test
    fun preservesIndentedListsAndLinksInsideCodeFences() {
        val source = "~~~markdown\n    - Code example\n[[label](https://example.com)]\n~~~"
        assertEquals(source, source.sanitizePatchChangelogMarkdown())
    }

    @Test
    fun handlesInlineDisclosureHeaderAndNestedDetails() {
        val source = "<details open><summary>Outer</summary>\n<details>\n<summary>Inner</summary>\n\nNotes\n</details>\n</details>"
        val result = source.sanitizePatchChangelogMarkdown()
        assertTrue("**Outer**" in result)
        assertTrue("**Inner**" in result)
        assertTrue("Notes" in result)
        assertTrue("<details" !in result)
    }
}
