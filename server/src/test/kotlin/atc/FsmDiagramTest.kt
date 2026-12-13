package atc

import ru.nsk.kstatemachine.visitors.export.exportToMermaidBlocking
import ru.nsk.kstatemachine.visitors.export.exportToPlantUmlBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The FSM diagram in docs/ is exported from the real plane machine by KStateMachine itself, so it can't drift:
 * this test writes the current export to server/build/fsm/ (CI uploads it) and fails while docs/ differs from it.
 * To refresh: copy server/build/fsm/fsm.puml and fsm.mmd into docs/.
 */
class FsmDiagramTest {
    private val machine = PlaneFsm(Airspace.load().stars.first()).machine

    /** GitHub's Mermaid rejects a bare `state X` before a composite `state Y {`: a plain `X` declares the same state. */
    private val mermaid = machine.exportToMermaidBlocking(showEventLabels = true)
        .replace(Regex("""(?m)^(\s*)state (\w+)[ \t]*$"""), "$1$2")

    /**
     * docs/fsm.md: one rendered ```mermaid block per top-level region (the whole machine is too big to read).
     * Transitions the exporter lists after the machine (across nesting levels) go with the region holding their source.
     */
    private fun markdown(mmd: String): String {
        val lines = mmd.lines()
        val rootEnd = lines.indexOfLast { it == "}" }
        val regions = mutableListOf<MutableList<String>>()
        for (l in lines.subList(2, rootEnd)) {
            if (l.trim() == "--") continue
            if (l.startsWith("    state ") && l.endsWith("{") && !l.startsWith("     ")) regions += mutableListOf<String>()
            regions.last() += l.removePrefix("    ")
        }
        val word = Regex("""\b\w+\b""")
        for (l in lines.drop(rootEnd + 1).filter { it.isNotBlank() }) {
            val src = l.trim().substringBefore(" ")
            (regions.firstOrNull { r -> r.any { word.findAll(it).any { m -> m.value == src } } } ?: regions.last()) += l
        }
        return buildString {
            appendLine("# Plane state machine")
            appendLine()
            appendLine("Generated from the real machine by FsmDiagramTest (KStateMachine's Mermaid export), one diagram per region.")
            appendLine("Transitions whose target is chosen at run time are not shown. Do not edit by hand.")
            for (r in regions) {
                appendLine(); appendLine("## " + r.first().removePrefix("state ").removeSuffix("{").trim()); appendLine()
                appendLine("```mermaid"); appendLine("stateDiagram-v2"); r.forEach { appendLine(it) }; appendLine("```")
            }
        }
    }

    @Test fun docsMatchTheMachine() {
        val out = File("build/fsm").apply { mkdirs() }
        val exports = mapOf(
            "fsm.puml" to machine.exportToPlantUmlBlocking(showEventLabels = true),
            "fsm.mmd" to mermaid,
            "fsm.md" to markdown(mermaid),
        )
        for ((name, text) in exports) File(out, name).writeText(text)
        for ((name, text) in exports) {
            val doc = File("../docs", name)
            assertEquals(text, if (doc.exists()) doc.readText() else "", "docs/$name is out of date: copy server/build/fsm/$name")
        }
    }
}
