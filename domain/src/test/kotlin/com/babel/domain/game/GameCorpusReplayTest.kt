package com.babel.domain.game

import com.babel.domain.acquisition.TextSourceEvent
import java.io.File
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/**
 * `GameCorpusTest` and `GameTextSourceReplayTest` on the computer: every scene
 * recorded on the device (`GameFrameRecorder`) is replayed through
 * [GameFrameReader] without a device, and prints what they print.
 *
 * Skipped when there is no recording (CI has none; the material is never
 * committed). Where the device's own log was put beside the recordings
 * (`device-corpus.txt`, `device-replay.txt`), the output must equal it, line
 * for line. A lookup the recording cannot answer fails the test and says what
 * to re-record. Steps: `docs/systems/game-text.md`, "Replaying the corpus on
 * the computer".
 */
class GameCorpusReplayTest {

    private val material: File? = System.getProperty("babel.material")?.let(::File)
    private val records: File? = material?.resolve("game-record")?.takeIf { it.isDirectory }

    @Test
    fun corpus() {
        val dir = records?.resolve("game-corpus")?.takeIf { it.isDirectory }
        val corpus = material?.resolve("game-corpus")
        assumeTrue("no recorded corpus (material-sample/game-record/game-corpus)", dir != null && corpus != null)
        val out = ArrayList<String>()
        val failures = ArrayList<String>()
        var checks = 0
        val problems = ArrayList<String>()
        val still = ArrayList<String>()
        val recorded = dir!!.listFiles { f -> f.name.endsWith(".rec") }.orEmpty().sortedBy { it.name }
        assumeTrue("no recorded scenes in $dir", recorded.isNotEmpty())
        val ms = measureTimeMillis {
            for (file in recorded) {
                val recording = GameRecording.parse(file)
                val replay = GameReplay(recording, corpus!!.resolve("${recording.name}.png"))
                if (!replay.pictureMatches) {
                    problems += "${recording.name}: the PNG decodes to ${replay.decoded.sha256} (${replay.decoded.pixels.width}x${replay.decoded.pixels.height}), " +
                        "the device recorded ${recording.sha256} (${recording.width}x${recording.height})"
                    continue
                }
                val expect = File(corpus, recording.name + ".expect").takeIf { it.exists() }?.readLines().orEmpty()
                    .filter { it.length > 2 && (it[0] == '+' || it[0] == '-') }
                val (published, reads, lastReading) = replayScene(recording, replay, "corpus")
                recording.problems.forEach { problems += "${recording.name}: $it" }
                replay.withdrawalMismatches.forEach { problems += "${recording.name}: withdrawal differs: $it" }
                replay.nonEmptyWithdrawals.forEach { still += "${recording.name}: $it" }
                for (rule in expect) {
                    checks++
                    val words = rule.substring(1).trim()
                    val found = published.any { words in it }
                    val ok = if (rule[0] == '+') found else !found
                    if (!ok) failures += "${recording.name}: ${if (rule[0] == '+') "missing" else "translated"} 「$words」"
                }
                out += "GAMECORPUS ${recording.name}: ${published.size} published ($reads reads)"
                published.forEach { out += "GAMECORPUS   $it" }
                lastReading.lines().forEach { out += "GAMECORPUS read $it" }
            }
        }
        failures.forEach { out += "GAMECORPUS FAIL $it" }
        out += "GAMECORPUS done: ${checks - failures.size}/$checks"
        write("jvm-corpus.txt", out)
        println("GAMECORPUS replay: ${recorded.size} scenes, ${ms} ms, ${out.size} lines, ${checks - failures.size}/$checks")
        if (still.isNotEmpty()) println("GAMECORPUS replay: withdrawals that returned something on a still screen:\n  " + still.joinToString("\n  "))
        failIfAny(problems)
        compareWithDevice("device-corpus.txt", out)
        // The device run's known failure stays the device run's: the replay must say the same.
        println("GAMECORPUS replay: ${failures.size} expectation(s) failed, as on the device")
    }

    @Test
    fun replay() {
        val dir = records?.resolve("game-sample")?.takeIf { it.isDirectory }
        assumeTrue("no recorded samples (material-sample/game-record/game-sample)", dir != null)
        val recorded = dir!!.listFiles { f -> f.name.endsWith(".rec") }.orEmpty().sortedBy { it.name }
        assumeTrue("no recorded samples in $dir", recorded.isNotEmpty())
        val out = ArrayList<String>()
        val problems = ArrayList<String>()
        for (file in recorded) {
            val recording = GameRecording.parse(file)
            val replay = GameReplay(recording, File(dir, recording.name + ".png"))
            if (!replay.pictureMatches) {
                problems += "${recording.name}: the PNG decodes to ${replay.decoded.sha256}, the device recorded ${recording.sha256}"
                continue
            }
            val elements = replayElements(recording, replay, "replay")
            recording.problems.forEach { problems += "${recording.name}: $it" }
            replay.withdrawalMismatches.forEach { problems += "${recording.name}: withdrawal differs: $it" }
            out += "GAMEREPLAY === ${recording.name}"
            for (it in elements) {
                val b = it.bounds
                val style = it.style
                val ink = style.foregroundColor?.let { c -> "%06x".format(c and 0xFFFFFF) }
                val look = "type=${style.glyphSizePx} ink=$ink " +
                    (style.backdrop?.let { g -> "erased(${g.rows} rows)" } ?: "boxed")
                out += "GAMEREPLAY   ${b.left},${b.top},${b.width}x${b.height}\t$look\t${it.text}"
            }
        }
        out += "GAMEREPLAY done"
        write("jvm-replay.txt", out)
        failIfAny(problems)
        compareWithDevice("device-replay.txt", out)
    }

    private data class Scene(val published: List<String>, val reads: Int, val lastReading: String)

    private fun replayScene(recording: GameRecording, replay: GameReplay, packageName: String): Scene = runBlocking {
        val reader = GameReplay.newReader()
        var reads = 0
        var last = ""
        reader.inspect = { read, kept, dialogue, speakers, why ->
            last = read.joinToString("\n") { l ->
                val k = kept.firstOrNull { it.bounds == l.bounds || (it.text.contains(l.text) && it.bounds.left <= l.bounds.left && it.bounds.right >= l.bounds.right && it.bounds.top <= l.bounds.top && it.bounds.bottom >= l.bounds.bottom) }
                val mark = when {
                    k == null -> "  "
                    k in speakers -> "N "
                    k in dialogue -> "D "
                    else -> "k "
                }
                "$mark${k?.let { why[it] } ?: ""} ${l.text}@${l.bounds.left},${l.bounds.top},${l.bounds.width}x${l.bounds.height} t=${l.typeHeight} e=${"%.0f".format(l.backdropError)}"
            }
            reads++
        }
        val events = mutableListOf<TextSourceEvent>()
        val collector = GameReplay.collect(reader, this, events)
        replay.run(reader, packageName)
        GameReplay.drain()
        collector.cancel()
        val shown = LinkedHashMap<String, String>()
        for (event in events) when (event) {
            is TextSourceEvent.Upserted -> event.elements.forEach { shown[it.id.value] = it.text }
            is TextSourceEvent.Removed -> event.ids.forEach { shown.remove(it.value) }
            else -> Unit
        }
        Scene(shown.values.toList(), reads, last)
    }

    private fun replayElements(recording: GameRecording, replay: GameReplay, packageName: String): List<com.babel.core.model.TextElement> = runBlocking {
        val reader = GameReplay.newReader()
        reader.inspect = { _, _, _, _, _ -> }
        val events = mutableListOf<TextSourceEvent>()
        val collector = GameReplay.collect(reader, this, events)
        replay.run(reader, packageName)
        GameReplay.drain()
        collector.cancel()
        events.filterIsInstance<TextSourceEvent.Upserted>().flatMap { it.elements }
    }

    private fun write(name: String, lines: List<String>) {
        val file = records!!.resolve(name)
        file.writeText(lines.joinToString("\n"), Charsets.UTF_8)
    }

    private fun failIfAny(problems: List<String>) {
        if (problems.isEmpty()) return
        fail(
            "The recording cannot answer the replay (${problems.size} problem(s)). " +
                "If a rule change made the reader ask for an area or a clock reading the device never saw, " +
                "${GameRecording.RERECORD}\n  " + problems.take(50).joinToString("\n  "),
        )
    }

    private fun compareWithDevice(name: String, replayed: List<String>) {
        val device = records!!.resolve(name).takeIf { it.exists() } ?: return
        val expected = device.readText(Charsets.UTF_8)
        val actual = replayed.joinToString("\n")
        if (expected == actual) return
        val e = expected.split("\n")
        val firstDifference = replayed.indices.firstOrNull { it >= e.size || e[it] != replayed[it] } ?: replayed.size
        fail(
            "JVM output differs from the device's ($name): ${replayed.size} lines against ${e.size}; first difference at line ${firstDifference + 1}.",
        )
    }

    @Test
    fun `unescapes what the recorder escapes`() {
        assertEquals("a\tb\nc\rd\\e", GameRecording.unesc("a\\tb\\nc\\rd\\\\e"))
        assertEquals(null, GameRecording.unesc("\\0"))
        assertTrue(GameRecording.unesc("") == "")
    }
}
