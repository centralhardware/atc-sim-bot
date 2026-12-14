package atc

import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.statemachine.ProcessingResult
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The flight region's allowed-transition matrix: every reachable state (a recipe of events from a fresh machine)
 * × every event → the resulting state, or IGNORED when the machine rejects it. The fixture was generated from the
 * machine before it was simplified; a refactor must reproduce it exactly. To regenerate on purpose: copy
 * server/build/fsm/fsm-matrix.txt (CI uploads it) over the fixture and list every changed cell in the commit.
 */
class FsmMatrixTest {
    private val air = Airspace.load()
    private val vkl = air.fix("VKL")!!
    private val star = air.stars.first { it.name == "GUPTA 3J" }
    private val r32l = air.runway("32L")!!
    private val established = Facts(locCapture = true, inInterceptZone = true)
    private fun s(f: Facts) = Sensed(f)

    private val clearedRecipe = listOf<Event>(HeadingEvent, IlsEvent(r32l))
    private val estRecipe = clearedRecipe + s(established)
    private val states: List<Pair<String, List<Event>>> = listOf(
        "ON_STAR" to listOf(),
        "VECTORED" to listOf(HeadingEvent),
        "DIRECT" to listOf(DirectEvent(vkl)),
        "CLEARED" to clearedRecipe,
        "APPROACH_TRANSITION" to listOf(HeadingEvent, IlsEvent(r32l, star.legs.takeLast(2))),
        "INTERCEPTING" to clearedRecipe + s(Facts(inInterceptZone = true)),
        "ESTABLISHED" to estRecipe,
        "ON_GLIDESLOPE" to estRecipe + s(Facts(gsCapture = true)),
        "HANDED_OFF" to estRecipe + HandoffEvent,
        "GO_AROUND" to estRecipe + GoAroundEvent,
        "HOLDING/ENTRY" to listOf(HoldEvent(vkl, 90.0)),
        "HOLDING/OUTBOUND" to listOf(HoldEvent(vkl, 90.0), s(Facts(holdFixReached = true))),
        "HOLDING/INBOUND" to listOf(HoldEvent(vkl, 90.0), s(Facts(holdFixReached = true)), s(Facts(holdOutboundDone = true))),
        "ORBITING(from ON_STAR)" to listOf(OrbitEvent),
        "ORBITING(from DIRECT)" to listOf(DirectEvent(vkl), OrbitEvent),
        "ORBITING(from HOLDING)" to listOf(HoldEvent(vkl, 90.0), OrbitEvent),
        "DEVIATING" to listOf(DeviationEvent),
        "TCAS_RA(from ON_STAR)" to listOf(s(Facts(raSense = 1))),
        "TCAS_RA(from ESTABLISHED)" to estRecipe + s(Facts(raSense = 1)),
        "DEPARTING" to listOf(DepartEvent),
        "VISUAL" to listOf(HeadingEvent, VisualEvent(r32l)),
    )
    private val events: List<Pair<String, () -> Event>> = listOf(
        "Heading" to { HeadingEvent }, "Altitude" to { AltitudeEvent }, "Speed" to { SpeedEvent },
        "Direct" to { DirectEvent(vkl) }, "DirectStarLeg" to { DirectEvent(vkl, 1) }, "ResumeStar" to { ResumeStarEvent(0) },
        "Ils" to { IlsEvent(r32l) }, "IlsVia" to { IlsEvent(r32l, star.legs.takeLast(2)) }, "Hold" to { HoldEvent(vkl, 90.0) },
        "GoAround" to { GoAroundEvent }, "Handoff" to { HandoffEvent }, "Deviation" to { DeviationEvent },
        "Orbit" to { OrbitEvent }, "Depart" to { DepartEvent },
        "s:collided" to { s(Facts(collided = true)) }, "s:outOfSector" to { s(Facts(outOfSector = true)) },
        "s:ra" to { s(Facts(raSense = 1)) }, "s:raClear" to { s(Facts(raClear = true)) },
        "s:collided+ra" to { s(Facts(collided = true, raSense = 1)) },
        "s:fixReached" to { s(Facts(fixReached = true)) }, "s:orbitDone" to { s(Facts(orbitDone = true)) },
        "s:weatherClear" to { s(Facts(weatherClear = true)) }, "s:established" to { s(established) },
        "s:interceptZone" to { s(Facts(inInterceptZone = true)) }, "s:gsCapture" to { s(Facts(gsCapture = true)) },
        "s:atThreshold" to { s(Facts(atThreshold = true)) }, "s:goAround" to { s(Facts(goAround = "unstable")) },
        "s:missedAlt" to { s(Facts(missedApproachAltReached = true)) },
        "s:holdFix" to { s(Facts(holdFixReached = true)) }, "s:holdOutDone" to { s(Facts(holdOutboundDone = true)) },
        "s:nothing" to { s(Facts()) },
        "Visual" to { VisualEvent(r32l) },
    )

    private fun describe(f: PlaneFsm) = f.phase.name + if (f.phase == Phase.HOLDING) "/" + f.holdLeg.name else ""

    @Test fun flightRegionMatrixIsUnchanged() {
        val text = buildString {
            for ((name, recipe) in states) {
                val probe = PlaneFsm(star).apply { recipe.forEach { process(it) } }
                appendLine("== $name (reached: ${describe(probe)})")
                for ((ev, make) in events) {
                    val f = PlaneFsm(star).apply { recipe.forEach { process(it) } }
                    val r = f.process(make())
                    appendLine("$ev -> " + if (r == ProcessingResult.IGNORED) "IGNORED" else describe(f))
                }
            }
        }
        val out = File("build/fsm").apply { mkdirs() }
        File(out, "fsm-matrix.txt").writeText(text)
        val fixture = FsmMatrixTest::class.java.getResource("/fsm-matrix.txt")?.readText() ?: ""
        assertEquals(fixture, text, "flight matrix changed: compare server/build/fsm/fsm-matrix.txt")
    }
}
