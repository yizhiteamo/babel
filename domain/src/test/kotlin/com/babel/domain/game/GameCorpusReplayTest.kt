package com.babel.domain.game

import com.babel.domain.acquisition.TextSourceEvent
import java.io.File
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/**
 * `GameCorpusTest` and `GameTextSourceReplayTest` on the computer: every scene
 * recorded on the device (`GameFrameRecorder`) is replayed through
 * [GameFrameReader] without a device, and emits the same `GAMECORPUS` /
 * `GAMEREPLAY` lines they print (keep output formatting in sync with
 * `GameCorpusTest` and `GameTextSourceReplayTest` in `:platform:game`).
 *
 * Skipped when there is no recording (CI has none; the material is never
 * committed). Compares directly against `device-corpus.log` and
 * `device-replay.log` in `material-sample/game-record/` and fails if either
 * log is missing. A lookup the recording cannot answer fails the test and says
 * what to re-record. Steps: `docs/systems/game-text.md`, "Replaying the corpus
 * on the computer".
 */
class GameCorpusReplayTest {

    private val material: File? = System.getProperty("babel.material")?.let(::File)
    private val records: File? = material?.resolve("game-record")?.takeIf { it.isDirectory }

    private data class CorpusSceneResult(
        val name: String,
        val lines: List<String>,
        val checks: Int,
        val failures: List<String>,
        val problems: List<String>,
        val still: List<String>,
        val rereadCalls: Int,
    )

    private data class SampleSceneResult(
        val lines: List<String>,
        val problems: List<String>,
    )

    @Test
    fun corpus() {
        val dir = records?.resolve("game-corpus")?.takeIf { it.isDirectory }
        val corpus = material?.resolve("game-corpus")
        assumeTrue("no recorded corpus (material-sample/game-record/game-corpus)", dir != null && corpus != null)
        val recorded = dir!!.listFiles { f -> f.name.endsWith(".rec") }.orEmpty().sortedBy { it.name }
        assumeTrue("no recorded scenes in $dir", recorded.isNotEmpty())

        val dispatcher = Dispatchers.Default.limitedParallelism(minOf(Runtime.getRuntime().availableProcessors(), 8))
        val results: List<CorpusSceneResult>
        val ms = measureTimeMillis {
            results = runBlocking {
                recorded.map { file ->
                    async(dispatcher) {
                        val recording = GameRecording.parse(file)
                        val replay = GameReplay(recording, corpus!!.resolve("${recording.name}.png"))
                        if (!replay.pictureMatches) {
                            return@async CorpusSceneResult(
                                name = recording.name,
                                lines = emptyList(),
                                checks = 0,
                                failures = emptyList(),
                                problems = listOf(
                                    "${recording.name}: the PNG decodes to ${replay.decoded.sha256} (${replay.decoded.pixels.width}x${replay.decoded.pixels.height}), " +
                                        "the device recorded ${recording.sha256} (${recording.width}x${recording.height})",
                                ),
                                still = emptyList(),
                                rereadCalls = 0,
                            )
                        }
                        val expect = File(corpus, recording.name + ".expect").takeIf { it.exists() }?.readLines().orEmpty()
                            .filter { it.length > 2 && (it[0] == '+' || it[0] == '-') }
                        val (published, reads, lastReading) = replayScene(replay, "corpus")
                        val sceneProblems = ArrayList<String>()
                        recording.problems.forEach { sceneProblems += "${recording.name}: $it" }
                        replay.withdrawalMismatches.forEach { sceneProblems += "${recording.name}: withdrawal differs: $it" }
                        val sceneStill = replay.nonEmptyWithdrawals.map { "${recording.name}: $it" }
                        val sceneFailures = ArrayList<String>()
                        var sceneChecks = 0
                        for (rule in expect) {
                            sceneChecks++
                            val words = rule.substring(1).trim()
                            val found = published.any { words in it }
                            val ok = if (rule[0] == '+') found else !found
                            if (!ok) sceneFailures += "${recording.name}: ${if (rule[0] == '+') "missing" else "translated"} 「$words」"
                        }
                        val sceneLines = ArrayList<String>()
                        sceneLines += "GAMECORPUS ${recording.name}: ${published.size} published ($reads reads)"
                        published.forEach { sceneLines += "GAMECORPUS   $it" }
                        lastReading.lines().forEach { sceneLines += "GAMECORPUS read $it" }
                        CorpusSceneResult(recording.name, sceneLines, sceneChecks, sceneFailures, sceneProblems, sceneStill, replay.rereadCalls)
                    }
                }.awaitAll()
            }
        }

        val out = ArrayList<String>()
        val failures = ArrayList<String>()
        var checks = 0
        val problems = ArrayList<String>()
        val still = ArrayList<String>()
        var totalRereads = 0
        for (result in results) {
            out += result.lines
            checks += result.checks
            failures += result.failures
            problems += result.problems
            still += result.still
            totalRereads += result.rereadCalls
        }
        failures.forEach { out += "GAMECORPUS FAIL $it" }
        out += "GAMECORPUS done: ${checks - failures.size}/$checks"
        write("jvm-corpus.txt", out)
        println("GAMECORPUS replay: ${recorded.size} scenes, ${ms} ms, ${out.size} lines, ${checks - failures.size}/$checks, rereads=$totalRereads")
        if (still.isNotEmpty()) println("GAMECORPUS replay: withdrawals that returned something on a still screen:\n  " + still.joinToString("\n  "))
        failIfAny(problems)
        compareWithDevice("device-corpus.log", "GAMECORPUS", out)
        // The device run's known failure stays the device run's: the replay must say the same.
        println("GAMECORPUS replay: ${failures.size} expectation(s) failed, as on the device")
    }

    @Test
    fun replay() {
        val dir = records?.resolve("game-sample")?.takeIf { it.isDirectory }
        assumeTrue("no recorded samples (material-sample/game-record/game-sample)", dir != null)
        val recorded = dir!!.listFiles { f -> f.name.endsWith(".rec") }.orEmpty().sortedBy { it.name }
        assumeTrue("no recorded samples in $dir", recorded.isNotEmpty())

        val results = runBlocking {
            recorded.map { file ->
                async(Dispatchers.Default) {
                    val recording = GameRecording.parse(file)
                    val replay = GameReplay(recording, File(dir, recording.name + ".png"))
                    if (!replay.pictureMatches) {
                        return@async SampleSceneResult(
                            lines = emptyList(),
                            problems = listOf("${recording.name}: the PNG decodes to ${replay.decoded.sha256}, the device recorded ${recording.sha256}"),
                        )
                    }
                    val elements = replayElements(replay, "replay")
                    val sceneProblems = ArrayList<String>()
                    recording.problems.forEach { sceneProblems += "${recording.name}: $it" }
                    replay.withdrawalMismatches.forEach { sceneProblems += "${recording.name}: withdrawal differs: $it" }
                    val sceneLines = ArrayList<String>()
                    sceneLines += "GAMEREPLAY === ${recording.name}"
                    for (it in elements) {
                        val b = it.bounds
                        val style = it.style
                        val ink = style.foregroundColor?.let { c -> "%06x".format(c and 0xFFFFFF) }
                        val look = "type=${style.glyphSizePx} ink=$ink " +
                            (style.backdrop?.let { g -> "erased(${g.rows} rows)" } ?: "boxed")
                        sceneLines += "GAMEREPLAY   ${b.left},${b.top},${b.width}x${b.height}\t$look\t${it.text}"
                    }
                    SampleSceneResult(sceneLines, sceneProblems)
                }
            }.awaitAll()
        }

        val out = ArrayList<String>()
        val problems = ArrayList<String>()
        for (result in results) {
            out += result.lines
            problems += result.problems
        }
        out += "GAMEREPLAY done"
        write("jvm-replay.txt", out)
        failIfAny(problems)
        compareWithDevice("device-replay.log", "GAMEREPLAY", out)
    }

    @Test
    fun sequentialCorpus() {
        val dir = records?.resolve("game-corpus")?.takeIf { it.isDirectory }
        val corpus = material?.resolve("game-corpus")
        assumeTrue("no recorded corpus (material-sample/game-record/game-corpus)", dir != null && corpus != null)
        val recorded = dir!!.listFiles { f -> f.name.endsWith(".rec") }.orEmpty().sortedBy { it.name }
        assumeTrue("no recorded scenes in $dir", recorded.isNotEmpty())

        // Baseline: each scene replayed in isolation with its own GameFrameReader.
        val dispatcher = Dispatchers.Default.limitedParallelism(minOf(Runtime.getRuntime().availableProcessors(), 8))
        val isolated = runBlocking {
            recorded.map { file ->
                async(dispatcher) {
                    val recording = GameRecording.parse(file)
                    val replay = GameReplay(recording, corpus!!.resolve("${recording.name}.png"))
                    assertTrue(replay.pictureMatches, "${recording.name}: PNG checksum mismatch")
                    val (published, reads, lastReading) = replayScene(replay, "corpus")
                    val lines = buildList {
                        add("GAMECORPUS ${recording.name}: ${published.size} published ($reads reads)")
                        published.forEach { add("GAMECORPUS   $it") }
                        lastReading.lines().forEach { add("GAMECORPUS read $it") }
                    }
                    recording.name to lines
                }
            }.awaitAll().toMap()
        }

        // Sequential: one shared GameFrameReader across all scenes, calling clear() between scenes.
        val sharedReader = GameReplay.newReader()
        val diffs = ArrayList<String>()
        val problems = ArrayList<String>()
        var seqRereads = 0
        runBlocking {
            for (file in recorded) {
                val recording = GameRecording.parse(file)
                val replay = GameReplay(recording, corpus!!.resolve("${recording.name}.png"))
                assertTrue(replay.pictureMatches, "${recording.name}: PNG checksum mismatch")
                val (published, reads, lastReading) = replaySceneWith(sharedReader, replay, "corpus")
                sharedReader.clear()
                seqRereads += replay.rereadCalls
                recording.problems.forEach { problems += "${recording.name}: $it" }
                val actual = buildList {
                    add("GAMECORPUS ${recording.name}: ${published.size} published ($reads reads)")
                    published.forEach { add("GAMECORPUS   $it") }
                    lastReading.lines().forEach { add("GAMECORPUS read $it") }
                }
                val expected = isolated.getValue(recording.name)
                if (actual != expected) {
                    val diffLines = actual.indices.union(expected.indices)
                        .filter { idx -> actual.getOrNull(idx) != expected.getOrNull(idx) }
                    diffs += "${recording.name}: ${diffLines.size} differing line(s) (actual=${actual.size}, expected=${expected.size})"
                }
            }
        }
        println("GAMECORPUS sequential: ${recorded.size} scenes, diffs=${diffs.size}, problems=${problems.size}, rereads=$seqRereads")
        failIfAny(problems)
        if (diffs.isNotEmpty()) {
            fail("Sequential replay with shared GameFrameReader differed on ${diffs.size} scene(s):\n  " + diffs.joinToString("\n  "))
        }
    }

    private data class Scene(val published: List<String>, val reads: Int, val lastReading: String)

    // Each scene uses its own single-threaded runBlocking loop so the UNDISPATCHED
    // SharedFlow collector always drains before cancel(), while scenes run in parallel.
    private fun replayScene(replay: GameReplay, packageName: String): Scene = runBlocking {
        replaySceneWith(GameReplay.newReader(), replay, packageName)
    }

    private suspend fun replaySceneWith(reader: GameFrameReader, replay: GameReplay, packageName: String): Scene = kotlinx.coroutines.coroutineScope {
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

    private fun replayElements(replay: GameReplay, packageName: String): List<com.babel.core.model.TextElement> = runBlocking {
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

    private fun compareWithDevice(logName: String, marker: String, replayed: List<String>) {
        val deviceLog = records!!.resolve(logName)
        if (!deviceLog.exists()) {
            fail(
                "Missing device log $logName in ${records.path}. " +
                    "Save it right after recording with: " +
                    "adb shell \"logcat -d -s System.out:I > /sdcard/Android/data/com.babel.platform.game.test/files/game-record/$logName\" " +
                    "and pull game-record/ (${GameRecording.RERECORD})",
            )
        }
        val expected = deviceLog.readLines(Charsets.UTF_8).mapNotNull { line ->
            val at = line.indexOf(marker)
            if (at >= 0) line.substring(at) else null
        }
        val actual = replayed.joinToString("\n")
        if (expected.joinToString("\n") == actual) return
        val firstDifference = replayed.indices.firstOrNull { it >= expected.size || expected[it] != replayed[it] } ?: replayed.size
        fail(
            "JVM output differs from the device's ($logName): ${replayed.size} lines against ${expected.size}; first difference at line ${firstDifference + 1}.",
        )
    }

    @Test
    fun `unescapes what the recorder escapes`() {
        assertEquals("a\tb\nc\rd\\e", GameRecording.unesc("a\\tb\\nc\\rd\\\\e"))
        assertEquals(null, GameRecording.unesc("\\0"))
        assertTrue(GameRecording.unesc("") == "")
    }
}
