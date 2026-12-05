package com.babel.domain.game

import com.babel.core.common.BabelLogger
import com.babel.core.model.CoordinateSpace
import com.babel.core.model.Revision
import com.babel.core.model.TextBounds
import com.babel.core.model.TextSourceType
import com.babel.domain.acquisition.TextSourceEvent
import com.babel.domain.game.GameFrameLook.GRID_COLUMNS
import com.babel.domain.game.GameFrameLook.GRID_ROWS
import com.babel.domain.game.GameFrameLook.lumaGridOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

class GameFrameReaderTest {

    private fun box(left: Int, top: Int, right: Int, bottom: Int) =
        TextBounds(left, top, right, bottom, CoordinateSpace.SCREEN)

    private fun grey(level: Int): Int {
        val c = level.coerceIn(0, 255)
        return GamePixels.rgb(c, c, c)
    }

    private fun frameOf(width: Int, height: Int, pixelAt: (x: Int, y: Int) -> Int): ArrayFramePixels {
        val data = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                data[y * width + x] = pixelAt(x, y)
            }
        }
        return ArrayFramePixels(width, height, data)
    }

    private fun sampledGridOf(pixels: FramePixels): IntArray {
        val raw = IntArray(GRID_COLUMNS * GRID_ROWS)
        for (row in 0 until GRID_ROWS) {
            val y = (row * pixels.height + pixels.height / 2) / GRID_ROWS
            for (col in 0 until GRID_COLUMNS) {
                val x = (col * pixels.width + pixels.width / 2) / GRID_COLUMNS
                raw[row * GRID_COLUMNS + col] = pixels.getPixel(x, y)
            }
        }
        return lumaGridOf(raw)
    }

    private fun rawLine(text: String, bounds: TextBounds): RawRecognisedLine = RawRecognisedLine(
        text = text,
        bounds = bounds,
        elements = listOf(
            RawElement(
                text = text,
                bounds = bounds,
                symbols = text.mapIndexed { index, ch ->
                    val l = bounds.left + bounds.width * index / text.length
                    val r = bounds.left + bounds.width * (index + 1) / text.length
                    RawSymbol(ch.toString(), box(l, bounds.top, r, bounds.bottom))
                },
            ),
        ),
    )

    private class FakeFramePort(
        override val pixels: FramePixels,
        private val gridValues: IntArray,
        private var wallNowMs: Long,
        private var elapsedNowMs: Long,
        private val onRecognise: suspend (left: Int, top: Int, right: Int, bottom: Int) -> List<RawRecognisedLine>,
        private val onReread: suspend (left: Int, top: Int, right: Int, bottom: Int, scale: Int) -> String? = { _, _, _, _, _ -> null },
    ) : GameFramePort {
        var recogniseCalls = 0
            private set

        override fun grid(): IntArray = gridValues.copyOf()

        override suspend fun recognise(left: Int, top: Int, right: Int, bottom: Int): List<RawRecognisedLine> {
            recogniseCalls += 1
            return onRecognise(left, top, right, bottom)
        }

        override suspend fun reread(left: Int, top: Int, right: Int, bottom: Int, scale: Int): String? =
            onReread(left, top, right, bottom, scale)

        override fun currentTimeMillis(): Long = wallNowMs

        override fun elapsedRealtimeMs(): Long = elapsedNowMs
    }

    private val window = box(0, 0, 1280, 720)
    private val dialogueBox = box(200, 520, 680, 560)
    private val sentenceText = "こんにちは、今日もいい天気ですね。"

    private val dialoguePanel = frameOf(1280, 720) { x, y ->
        if (x in 208..660 && y in 528..550 && (x % 4) < 2) grey(25) else grey(240)
    }
    private val dialogueGrid = sampledGridOf(dialoguePanel)

    @Test
    fun `publishes settled line only after two agreeing frames`() = runTest {
        val reader = GameFrameReader()
        val events = mutableListOf<TextSourceEvent>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            reader.events().collect { events += it }
        }
        val inspectedReads = mutableListOf<List<String>>()
        reader.inspect = { read, _, _, _, _ -> inspectedReads += read.map { it.text } }

        // Frame 1: read and kept as dialogue, but held until a second agreeing frame arrives.
        val port1 = FakeFramePort(
            pixels = dialoguePanel,
            gridValues = dialogueGrid,
            wallNowMs = 5_000L,
            elapsedNowMs = 1_000L,
            onRecognise = { _, _, _, _ -> listOf(rawLine(sentenceText, dialogueBox)) },
        )
        reader.readOne(port1, window, "pkg.game")
        yield()
        assertEquals(listOf(listOf(sentenceText)), inspectedReads)
        assertTrue(events.isEmpty())
        assertEquals(1, port1.recogniseCalls)

        // Frame 2: unchanged grid offers the reading a second time without re-running OCR and publishes it.
        val port2 = FakeFramePort(
            pixels = dialoguePanel,
            gridValues = dialogueGrid,
            wallNowMs = 5_500L,
            elapsedNowMs = 1_500L,
            onRecognise = { _, _, _, _ -> listOf(rawLine(sentenceText, dialogueBox)) },
        )
        reader.readOne(port2, window, "pkg.game")
        yield()
        assertEquals(0, port2.recogniseCalls)
        assertEquals(1, events.size)
        val upserted = events.single() as TextSourceEvent.Upserted
        assertEquals(listOf(sentenceText), upserted.elements.map { it.text })
        assertEquals(1, reader.stats.published.get())
        collector.cancel()
    }

    @Test
    fun `withdraws published line when screen changes via withdrawReplaced or blank frame`() = runTest {
        val reader = GameFrameReader()
        val events = mutableListOf<TextSourceEvent>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            reader.events().collect { events += it }
        }

        // Publish on two agreeing frames first.
        reader.readOne(
            FakeFramePort(dialoguePanel, dialogueGrid, 5_000L, 1_000L, { _, _, _, _ -> listOf(rawLine(sentenceText, dialogueBox)) }),
            window,
            "pkg.game",
        )
        reader.readOne(
            FakeFramePort(dialoguePanel, dialogueGrid, 5_500L, 1_500L, { _, _, _, _ -> listOf(rawLine(sentenceText, dialogueBox)) }),
            window,
            "pkg.game",
        )
        yield()
        val firstElement = (events.single() as TextSourceEvent.Upserted).elements.single()
        events.clear()

        // Unchanged screen does NOT withdraw in withdrawReplaced.
        val stillWithdrawal = reader.withdrawReplaced(
            FakeFramePort(dialoguePanel, dialogueGrid, 5_600L, 1_600L, { _, _, _, _ -> emptyList() }),
        )
        yield()
        assertTrue(stillWithdrawal.removed.isEmpty())
        assertTrue(events.isEmpty())

        // 1. Pre-read fast path: covering the published box with a dark patch withdraws immediately.
        val occludedPanel = frameOf(1280, 720) { x, y ->
            if (x in 200..420 && y in 520..560) grey(15) else grey(240)
        }
        val occludedWithdrawal = reader.withdrawReplaced(
            FakeFramePort(occludedPanel, sampledGridOf(occludedPanel), 5_700L, 1_700L, { _, _, _, _ -> emptyList() }),
        )
        yield()
        assertEquals(listOf(firstElement.id), occludedWithdrawal.removed)
        assertEquals(listOf<TextSourceEvent>(TextSourceEvent.Removed(listOf(firstElement.id))), events)
        events.clear()

        // 2. Read path: re-publish a second line, then present a blank panel in readOne and verify Removed is emitted.
        val secondText = "次の場面へ進みましょう、先生。"
        reader.readOne(
            FakeFramePort(dialoguePanel, dialogueGrid, 10_000L, 2_000L, { _, _, _, _ -> listOf(rawLine(secondText, dialogueBox)) }),
            window,
            "pkg.game",
        )
        reader.readOne(
            FakeFramePort(dialoguePanel, dialogueGrid, 10_500L, 2_500L, { _, _, _, _ -> listOf(rawLine(secondText, dialogueBox)) }),
            window,
            "pkg.game",
        )
        yield()
        val secondElement = (events.single() as TextSourceEvent.Upserted).elements.single()
        events.clear()

        val blankPanel = frameOf(1280, 720) { _, _ -> grey(240) }
        reader.readOne(
            FakeFramePort(blankPanel, sampledGridOf(blankPanel), 15_000L, 3_000L, { _, _, _, _ -> emptyList() }),
            window,
            "pkg.game",
        )
        yield()
        assertEquals(listOf<TextSourceEvent>(TextSourceEvent.Removed(listOf(secondElement.id))), events)
        collector.cancel()
    }

    @Test
    fun `clear emits Cleared and resets reader state to initial`() = runTest {
        val reader = GameFrameReader()
        val events = mutableListOf<TextSourceEvent>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            reader.events().collect { events += it }
        }

        // Publish on two agreeing frames at t = 5_000..5_500 ms (whole read at 5_000 ms, offered populated).
        reader.readOne(
            FakeFramePort(dialoguePanel, dialogueGrid, 5_000L, 1_000L, { _, _, _, _ -> listOf(rawLine(sentenceText, dialogueBox)) }),
            window,
            "pkg.game",
        )
        reader.readOne(
            FakeFramePort(dialoguePanel, dialogueGrid, 5_500L, 1_500L, { _, _, _, _ -> listOf(rawLine(sentenceText, dialogueBox)) }),
            window,
            "pkg.game",
        )
        yield()
        val beforeClear = (events.single() as TextSourceEvent.Upserted).elements.single()
        assertEquals(Revision(0L), beforeClear.revision)
        assertEquals(1_500L, reader.activeAt)
        events.clear()

        // Act: clear() resets lock-protected and pre-lock reader state and emits Cleared(GAME).
        reader.clear()
        yield()
        assertEquals(listOf<TextSourceEvent>(TextSourceEvent.Cleared(TextSourceType.GAME)), events)
        events.clear()

        // First frame after clear() at t = 6_000 ms:
        // - re-runs whole-frame OCR because lastGrid and lastWholeAt were reset;
        // - updates activeAt to 2_200L because offered was cleared;
        // - emits no event yet on this first post-clear reading (descriptive check).
        val postClearPort1 = FakeFramePort(
            pixels = dialoguePanel,
            gridValues = dialogueGrid,
            wallNowMs = 6_000L,
            elapsedNowMs = 2_200L,
            onRecognise = { _, _, _, _ -> listOf(rawLine(sentenceText, dialogueBox)) },
        )
        reader.readOne(postClearPort1, window, "pkg.game")
        yield()
        assertEquals(1, postClearPort1.recogniseCalls)
        assertEquals(2_200L, reader.activeAt)
        assertTrue(events.isEmpty())

        // Occluding the old box at t = 6_200 ms withdraws nothing because published/erased looks were cleared.
        val occludedPanel = frameOf(1280, 720) { x, y ->
            if (x in 200..420 && y in 520..560) grey(15) else grey(240)
        }
        val afterClearWithdraw = reader.withdrawReplaced(
            FakeFramePort(occludedPanel, sampledGridOf(occludedPanel), 6_200L, 2_300L, { _, _, _, _ -> emptyList() }),
        )
        yield()
        assertTrue(afterClearWithdraw.removed.isEmpty())
        assertTrue(events.isEmpty())

        // Second agreeing frame after clear() publishes again under incremented session revision (1).
        reader.readOne(
            FakeFramePort(dialoguePanel, dialogueGrid, 6_500L, 2_500L, { _, _, _, _ -> listOf(rawLine(sentenceText, dialogueBox)) }),
            window,
            "pkg.game",
        )
        yield()
        val afterClear = (events.single() as TextSourceEvent.Upserted).elements.single()
        assertEquals(Revision(1L), afterClear.revision)
        collector.cancel()
    }

    @Test
    fun `recognise exception reads frame as empty logs warning and rethrows cancellation`() = runTest {
        val warnings = mutableListOf<Pair<String, String>>()
        val recordingLogger = object : BabelLogger {
            override fun debug(tag: String, message: String) = Unit
            override fun info(tag: String, message: String) = Unit
            override fun warn(tag: String, message: String, throwable: Throwable?) {
                warnings += tag to message
            }
            override fun error(tag: String, message: String, throwable: Throwable?) = Unit
        }
        val reader = GameFrameReader(logger = recordingLogger)
        val events = mutableListOf<TextSourceEvent>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            reader.events().collect { events += it }
        }
        var lastInspectedRead: List<GameLine>? = null
        reader.inspect = { read, _, _, _, _ -> lastInspectedRead = read }

        // Runtime failure inside port.recognise is caught, logged, and treated as an empty reading.
        val failingPort = FakeFramePort(
            pixels = dialoguePanel,
            gridValues = dialogueGrid,
            wallNowMs = 5_000L,
            elapsedNowMs = 1_000L,
            onRecognise = { _, _, _, _ -> throw IllegalStateException("ML Kit failed") },
        )
        reader.readOne(failingPort, window, "pkg.game")
        yield()
        assertEquals(emptyList(), lastInspectedRead)
        assertTrue(events.isEmpty())
        assertEquals(listOf("GameText" to "recognition failed"), warnings)

        // CancellationException must still propagate instead of being swallowed as an empty frame.
        val cancelledPort = FakeFramePort(
            pixels = dialoguePanel,
            gridValues = dialogueGrid,
            wallNowMs = 10_000L,
            elapsedNowMs = 2_000L,
            onRecognise = { _, _, _, _ -> throw CancellationException("cancelled") },
        )
        assertFailsWith<CancellationException> {
            reader.readOne(cancelledPort, window, "pkg.game")
        }
        collector.cancel()
    }

    @Test
    fun `clear drops refiner reread cache so same first reading re-reads after screen switch`() = runTest {
        val reader = GameFrameReader()
        val events = mutableListOf<TextSourceEvent>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            reader.events().collect { events += it }
        }
        val firstReadText = "治癒力を955増加。"
        var rereadAnswer = "治癒力を1955増加。"
        var rereadCalls = 0

        fun makePort(wallMs: Long, elapsedMs: Long) = FakeFramePort(
            pixels = dialoguePanel,
            gridValues = dialogueGrid,
            wallNowMs = wallMs,
            elapsedNowMs = elapsedMs,
            onRecognise = { _, _, _, _ -> listOf(rawLine(firstReadText, dialogueBox)) },
            onReread = { _, _, _, _, _ ->
                rereadCalls += 1
                rereadAnswer
            },
        )

        reader.readOne(makePort(5_000L, 1_000L), window, "pkg.game")
        reader.readOne(makePort(5_500L, 1_500L), window, "pkg.game")
        yield()
        assertEquals("治癒力を1955増加。", (events.single() as TextSourceEvent.Upserted).elements.single().text)
        val callsBeforeClear = rereadCalls
        events.clear()

        // After clear(), the same coordinates and first-read text must invoke reread again instead of returning stale cache.
        reader.clear()
        yield()
        events.clear()

        rereadAnswer = "治癒力を2955増加。"
        reader.readOne(makePort(6_000L, 2_000L), window, "pkg.game")
        reader.readOne(makePort(6_500L, 2_500L), window, "pkg.game")
        yield()
        assertTrue(rereadCalls > callsBeforeClear, "expected reread to be called again after clear()")
        assertEquals("治癒力を2955増加。", (events.single() as TextSourceEvent.Upserted).elements.single().text)
        collector.cancel()
    }
}
