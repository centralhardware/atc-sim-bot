package atc

import kotlin.test.*

/** The HELP page is checked against the parser, so it can't drift from what is actually accepted. */
class HelpTest {
    private val air = Airspace.load()
    private val sections = helpSections(air)
    private val entries = sections.flatMap { it.entries }
    private fun kindOf(c: Cmd) = c::class.simpleName

    @Test fun everyExampleParsesToItsCommand() {
        for (e in entries) {
            for (s in e.short) assertTrue(parseCommands(s)?.any { kindOf(it) == e.kind } == true, "${e.title}: short form \"$s\" gives ${parseCommands(s)}")
            for (p in e.phrases) assertTrue(parsePhrase(p)?.any { kindOf(it) == e.kind } == true, "${e.title}: phrase \"$p\" gives ${parsePhrase(p)}")
            assertTrue(e.short.isNotEmpty() || e.phrases.isNotEmpty(), "${e.title}: no example")
        }
        assertTrue(sections.none { s -> "{" in s.text || s.entries.any { e -> (e.short + e.phrases).any { "{" in it } } }, "an unfilled placeholder")
    }

    @Test fun everyPhraseRuleHasAnExample() {
        val matched = entries.flatMap { it.phrases }.flatMap { phraseRulesMatching(it) }.toSet()
        val missing = (0 until PHRASE_RULE_COUNT).filter { it !in matched }
        assertTrue(missing.isEmpty(), "phrase rules without a HELP example (by index in Phrase.kt): $missing")
    }

    @Test fun everyCommandKindHasAnEntry() {
        val kinds = Cmd::class.java.declaredClasses.filter { Cmd::class.java.isAssignableFrom(it) }.map { it.simpleName }.toSet()
        assertTrue(kinds.size > 20, "found $kinds")
        assertEquals(emptySet(), kinds - entries.map { it.kind }.toSet(), "commands without a HELP entry")
    }
}
