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

    @Test fun docsMatchTheMachine() {
        val out = File("build/fsm").apply { mkdirs() }
        val exports = mapOf(
            "fsm.puml" to machine.exportToPlantUmlBlocking(showEventLabels = true),
            "fsm.mmd" to machine.exportToMermaidBlocking(showEventLabels = true),
        )
        for ((name, text) in exports) File(out, name).writeText(text)
        for ((name, text) in exports) {
            val doc = File("../docs", name)
            assertEquals(text, if (doc.exists()) doc.readText() else "", "docs/$name is out of date: copy server/build/fsm/$name")
        }
    }
}
