package com.babel.domain.game

import com.babel.core.common.BabelLogger
import com.babel.core.common.Redact
import com.babel.core.model.TextBounds
import com.babel.core.model.TextSourceType
import com.babel.domain.acquisition.TextSourceEvent
import com.babel.domain.game.GameFrameLook.GRID_COLUMNS
import com.babel.domain.game.GameFrameLook.GRID_ROWS
import com.babel.domain.game.GameFrameLook.dimmed
import com.babel.domain.game.GameFrameLook.frontLayer
import com.babel.domain.game.GameFrameLook.sceneChanged
import com.babel.domain.game.GameLineRefiner.Companion.atDividers
import com.babel.domain.game.GameLineRefiner.Companion.atIcons
import com.babel.domain.game.GameLineRefiner.Companion.atInkGaps
import com.babel.domain.game.GameLineRefiner.Companion.separated
import com.babel.domain.game.GameLineRefiner.Companion.withBracketedParts
import com.babel.domain.game.GameLineRefiner.Companion.withWordPiecesJoined
import com.babel.domain.game.GameLineRefiner.Companion.withoutTail
import com.babel.domain.game.GameLineStyle.colouredMarkInside
import com.babel.domain.game.GameLineStyle.typeHeight
import com.babel.domain.game.GamePanelSampler.BAND_MARGIN_CELLS
import com.babel.domain.game.GamePanelSampler.backdropError
import com.babel.domain.game.GamePanelSampler.changedBoxes
import com.babel.domain.game.GamePanelSampler.onItsPanel
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Platform-provided inputs for reading one captured frame of a game window in
 * [GameFrameReader].
 *
 * Keeps Android `Bitmap`, ML Kit, and platform clocks out of `:domain`, and
 * serves as the single seam for recording on device and replaying on the JVM.
 */
interface GameFramePort {
    val pixels: FramePixels

    /** Mean brightness of a [GRID_COLUMNS] x [GRID_ROWS] scaled grid, for [ChangedBand]. */
    fun grid(): IntArray

    /**
     * Runs OCR on `[left, right)` x `[top, bottom)` of the frame and returns
     * lines in the full frame's coordinates. Throws on failure just like the
     * underlying recogniser.
     */
    suspend fun recognise(left: Int, top: Int, right: Int, bottom: Int): List<RawRecognisedLine>

    /**
     * What the recogniser reads in `[left, right)` x `[top, bottom)` on a margin
     * of its own backdrop, scaled by [scale]; `null` when too small or when it fails.
     */
    suspend fun reread(left: Int, top: Int, right: Int, bottom: Int, scale: Int = 1): String?

    /** Wall-clock time in milliseconds (`System.currentTimeMillis()`). */
    fun currentTimeMillis(): Long

    /** Monotonic elapsed time in milliseconds (`SystemClock.elapsedRealtime()`). */
    fun elapsedRealtimeMs(): Long
}

/**
 * Pure post-capture frame reader for game mode: changed-band/part selection,
 * post-OCR line splitting and re-reads, script/dialogue filtering, cross-frame
 * line settling, style calibration, and overlay withdrawal.
 *
 * Concurrency:
 * - Pre-lock state (`lastGrid`, `lastLines`, `lastWholeAt`, `offered`,
 *   [GameLineRefiner], and pre-lock methods of [GameSceneSession]) is mutated
 *   only on the single [readOne] consumer coroutine (or reset inside [lock] in [clear]).
 * - Settling, publication, withdrawal, and reset ([GameSceneSession.settle],
 *   [GameSceneSession.buildElements], [GameSceneSession.withdrawReplaced],
 *   [GameSceneSession.clear], [GameStyleMemory]) run inside [lock].
 */
class GameFrameReader(
    private val logger: BabelLogger = BabelLogger.NoOp,
    private val pace: CapturePace = CapturePace(),
) {

    class Stats {
        val reads = Array(KINDS.size) { AtomicInteger() }
        val published = AtomicInteger()
        val withdrawn = AtomicInteger()
        val moved = AtomicInteger()

        companion object {
            /** The kinds of reading counted by [Stats], as [readOne] names them. */
            val KINDS = listOf("unchanged", "parts", "band", "whole")

            fun kindOf(how: String): Int = when {
                how == "unchanged" -> 0
                how.endsWith("%") -> 1
                how.startsWith("band") -> 2
                else -> 3
            }
        }
    }

    private val events = MutableSharedFlow<TextSourceEvent>(extraBufferCapacity = 16)

    fun events(): Flow<TextSourceEvent> = events.asSharedFlow()

    private val lock = Mutex()

    /** The grid the last read frame was compared on, and what was read from it. */
    private var lastGrid: IntArray? = null
    private var lastLines: List<GameLine> = emptyList()
    private var lastWholeAt = 0L

    /** The words [readOne] offered for translation lately, and when; see [active]. */
    private val offered = HashMap<String, Long>()

    private val styleMemory = GameStyleMemory()
    private val refiner = GameLineRefiner()
    private val scene = GameSceneSession()

    /** When anything last happened on the game's screen, in elapsed-realtime ms; see [CapturePace]. */
    @Volatile
    var activeAt: Long = 0L

    /** The device's thermal level as last read, for [readOne]'s whole readings. */
    @Volatile
    var heatLevel: ThermalLevel = ThermalLevel.NONE

    /**
     * For tests that hold the rules against scenes (`GameCorpusTest`): each
     * frame's reading, what was kept and joined, and what of it is dialogue
     * and speakers. Never set in the app.
     */
    var inspect: ((read: List<GameLine>, kept: List<GameLine>, dialogue: Set<GameLine>, speakers: Set<GameLine>, why: Map<GameLine, String>) -> Unit)? = null

    val stats = Stats()

    private fun active(port: GameFramePort) {
        activeAt = port.elapsedRealtimeMs()
    }

    suspend fun readOne(
        port: GameFramePort,
        windowBounds: TextBounds,
        packageName: String,
        stillOnScreen: (GameLine) -> Boolean = { false },
        stillInPieces: (TextBounds, Int) -> Boolean? = { _, _ -> null },
        unchangedSince: (TextBounds) -> Boolean = { true },
    ) {
        val started = port.currentTimeMillis()
        val pixels = port.pixels
        val grid = port.grid()
        // Moving art where nothing was read lately is left alone between
        // whole readings (`artUntil`): the home screen behind a chat animates
        // in six places, and each was read again, frame after frame, for
        // nothing — reading them took longer than reading the frame whole.
        val nowMs = port.currentTimeMillis()
        val wholeEvery = pace.wholeEveryMs(port.elapsedRealtimeMs() - activeAt, heatLevel)
        // Whole while a line of dialogue is typing out, too: read in parts, the
        // typed end of 「今どきフィルムカメラ……それもモノクロフィルムは」
        // came from a part that began inside 「モノクロ」, the rest from the
        // reading before, and the line settled as three pieces with 「クロ」
        // untranslated between them.
        val wholeDue = nowMs - lastWholeAt >= wholeEvery || scene.typedLately
        val seen = scene.seenGrid(grid, lastGrid, wholeDue, nowMs)
        // A whole reading when one is due, changed or not: a reading taken
        // while a screen slid in — the title's box taking in the back button,
        // read as lettering on art — was otherwise offered again on every
        // still frame after, and the page's title was never translated.
        val band = if (wholeDue && lastGrid != null) ChangedBand.Rows(0, GRID_ROWS - 1) else ChangedBand.of(lastGrid, seen, GRID_COLUMNS)
        val lastGridBefore = lastGrid
        val linesBefore = lastLines
        // A cut or a fade moves the whole picture a long way; an animated
        // character only moves part of it a little. Most frames of a story
        // scene are read whole for the second reason, so extent alone would
        // call every frame a new scene.
        val sceneChanged = sceneChanged(lastGrid, grid)

        val read: List<GameLine>
        val how: String
        var readParts: List<IntArray> = emptyList()
        if (band == null) {
            // Nothing moved: the last reading stands, and is offered again so
            // that two frames agreeing still settles a line.
            read = lastLines
            how = "unchanged"
        } else {
            val cellHeight = pixels.height.toFloat() / GRID_ROWS
            val (top, bottom) = ChangedBand.widened(
                lastLines,
                ((band.first - BAND_MARGIN_CELLS) * cellHeight).toInt().coerceAtLeast(0),
                ((band.last + 1 + BAND_MARGIN_CELLS) * cellHeight).toInt().coerceAtMost(pixels.height),
                margin = cellHeight.toInt() / 2,
                frameHeight = pixels.height,
            )
            // Only the parts that changed, when they are a part of the frame:
            // a chat beside a list that did not move, the home screen's art
            // animating at the frame's ends, and the whole frame was read
            // every time. Each part's edges are moved out to blank panel
            // first: cut through an avatar, the avatar's edge was read as part
            // of the name beside it, which then matched nothing.
            val boxes = if (wholeDue) null else changedBoxes(pixels, lastGrid, lastLines, seen)
            val boxArea = boxes?.sumOf { (it[2] - it[0]).toLong() * (it[3] - it[1]) } ?: Long.MAX_VALUE
            val fresh = if (boxes != null && boxes.isNotEmpty() && boxArea < pixels.width.toLong() * pixels.height * PART_AREA_FRACTION) {
                how = "${boxes.size} parts, ${boxArea * 100 / (pixels.width.toLong() * pixels.height)}%"
                var merged = lastLines
                for (box in boxes) {
                    val (l, t, r, b) = box.toList()
                    merged = ChangedBand.mergeBox(merged, recognise(port, l, t, r, b), l, t, r, b)
                }
                readParts = boxes
                frontLayer(pixels, merged)
            } else if (bottom - top >= pixels.height * WHOLE_FRAME_FRACTION || wholeDue) {
                how = "whole"
                // The art mask outlives a whole reading taken because much
                // changed; only the periodic one, which ignores it, renews it.
                if (wholeDue) {
                    lastWholeAt = nowMs
                    scene.clearArtMask()
                }
                frontLayer(pixels, recognise(port, 0, 0, pixels.width, pixels.height))
            } else {
                how = "band ${bottom - top}px"
                frontLayer(pixels, ChangedBand.merge(lastLines, recognise(port, 0, top, pixels.width, bottom), top, bottom))
            }
            read = scene.keepUnchanged(pixels, lastLines, fresh)
            lastGrid = grid
            lastLines = read
        }
        val readMs = port.currentTimeMillis() - started

        val selected = scene.updateScriptAndSelect(read, pixels.height, pixels.width)
        scene.updateArtMask(read, linesBefore, lastGridBefore, grid, readParts, how, pixels.width, pixels.height, nowMs, wholeEvery)
        val (kept, dialogue, speakers) = scene.resolveDialogue(
            pixels, read, selected, sceneChanged, now = port.currentTimeMillis(), inspect = inspect,
        )
        val (labels, shown) = scene.selectShown(pixels, read, kept, dialogue, unchangedSince)
        // Why each kept line is not offered, as numbers: not said, moved
        // since, or behind a dimmer.
        val withheld = kept.filter { k -> shown.none { it === k } }
        if (withheld.isNotEmpty()) {
            logger.debug(
                TAG,
                "withheld " + withheld.joinToString { k ->
                    val why = when {
                        k !in dialogue && labels.none { it.bounds == k.bounds } -> "unsaid"
                        !unchangedSince(k.bounds) -> "moving"
                        dimmed(pixels, k.bounds) -> "dimmed"
                        else -> "?"
                    }
                    "$why@${k.bounds.left},${k.bounds.top} len=${k.text.length}"
                },
            )
        }
        // Words to translate not offered lately: a line typing out, a new
        // one. Not every word read — over a student's waterfall the
        // recogniser read new nonsense off the art every frame — nor a word
        // coming and going: on a translucent panel 「サポーター」 and
        // 「あサポータ」 took turns, and the screen never counted as still.
        val offeredAt = port.currentTimeMillis()
        if (shown.any { it.text !in offered }) active(port)
        shown.forEach { offered[it.text] = offeredAt }
        offered.values.removeAll { offeredAt - it > OFFERED_KEPT_MS }
        lock.withLock {
            val (update, gone) = scene.settle(
                pixels, read, shown, dialogue, speakers, sceneChanged,
                typingNowMs = nowMs, settleNowMs = port.currentTimeMillis(),
                stillOnScreen = stillOnScreen, stillInPieces = stillInPieces,
            )
            if (update.keptOver.isNotEmpty()) {
                logger.debug(TAG, "kept " + update.keptOver.entries.joinToString { (k, how) -> "${k.substringAfterLast('@')} $how" })
            }
            if (gone.isNotEmpty()) events.emit(TextSourceEvent.Removed(gone))
            stats.withdrawn.addAndGet(gone.size)
            if (gone.isNotEmpty()) active(port)
            if (update.gone.isNotEmpty()) {
                // Where and why, never what: the key's text is screen text.
                logger.debug(TAG, "withdrawn " + update.gone.joinToString { "${it.substringAfterLast('@')} ${update.why[it]}" })
            }
            val batch = scene.buildElements(
                pixels, read, shown, dialogue, speakers, update, windowBounds, packageName, styleMemory, refiner.iconBoxes,
            )
            if (batch.repainted.isNotEmpty()) {
                logger.debug(TAG, "repainted " + batch.repainted.joinToString { "${it.id.value} weight=${it.style.strokeWeight?.let { w -> "%.2f".format(w) }}" })
            }
            for ((settled, element) in batch.settled) {
                logger.debug(
                    TAG,
                    "settled ${element.id.value} ${Redact.text(settled.line.text)}@${settled.line.bounds.left},${settled.line.bounds.top}," +
                        "${settled.line.bounds.width}x${settled.line.bounds.height} type=${settled.line.typeHeight} " +
                        "${if (element.style.backdrop != null) "erased" else "boxed"} " +
                        "outline=${element.style.outlineColor != null} accent=${element.style.accentColor?.let { "%06x".format(it and 0xFFFFFF) }} ink=${element.style.foregroundColor?.let { "%06x".format(it and 0xFFFFFF) }} centred=${element.style.centred} weight=${element.style.strokeWeight?.let { "%.2f".format(it) }} " +
                        "after ${settled.settledAfterMs}ms",
                )
            }
            if (batch.weighed.isNotEmpty()) {
                events.emit(TextSourceEvent.Upserted(batch.weighed))
                stats.published.addAndGet(batch.weighed.size)
                active(port)
            }
        }
        stats.reads[Stats.kindOf(how)].incrementAndGet()
        logger.debug(TAG, "read $how: ${read.size} lines, kept ${kept.size}, in ${readMs}ms")
        // What was left out and why, as numbers: where a line was, how tall,
        // how busy behind it. Never its words.
        val left = read.filter { line -> selected.none { it === line } }
        if (left.isNotEmpty()) {
            logger.debug(
                TAG,
                "left out " + left.joinToString { l ->
                    "${GameTextFilter.judge(l, minOf(pixels.height, pixels.width))}@${l.bounds.left},${l.bounds.top},${l.bounds.width}x${l.bounds.height}" +
                        " t=${l.typeHeight} e=${"%.0f".format(l.backdropError)}"
                },
            )
        }
    }

    /**
     * Withdraws, before reading the frame, every published line whose place
     * now shows something else. Read first, a scrolled chat's translations
     * stood over the bubbles that had moved in for as long as the recogniser
     * took — half a second to a second and a half a frame.
     */
    suspend fun withdrawReplaced(port: GameFramePort): GameSceneSession.Withdrawal {
        val out = lock.withLock { scene.withdrawReplaced(port.pixels) }
        val (moved, ids) = out
        if (moved.isNotEmpty()) {
            events.emit(TextSourceEvent.Upserted(moved))
            stats.moved.addAndGet(moved.size)
            active(port)
            logger.debug(TAG, "moved before reading: ${moved.size}")
        }
        if (ids.isNotEmpty()) events.emit(TextSourceEvent.Removed(ids))
        stats.withdrawn.addAndGet(ids.size)
        if (ids.isNotEmpty()) active(port)
        if (ids.isNotEmpty()) logger.debug(TAG, "withdrawn before reading: ${ids.size}")
        return out
    }

    suspend fun clear() {
        lock.withLock {
            scene.clear()
            lastGrid = null
            lastLines = emptyList()
            lastWholeAt = 0L
            offered.clear()
            styleMemory.clear()
            refiner.clear()
        }
        events.emit(TextSourceEvent.Cleared(TextSourceType.GAME))
    }

    /**
     * Reads `[left, right)` x `[top, bottom)` via [port], returning refined
     * lines in the frame's coordinates. The backdrop is judged on the frame's
     * own pixels around each line, so a band's edge cannot make a panel look
     * like artwork.
     */
    private suspend fun recognise(
        port: GameFramePort,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ): List<GameLine> = try {
        // Icons are those of the area read now; elsewhere the last stand.
        refiner.clearIconsIn(left, top, right, bottom)
        val rawLines = port.recognise(left, top, right, bottom)
        val pixels = port.pixels
        val width = pixels.width
        val height = pixels.height
        val rereadPart: suspend (Int, Int, Int, Int, Int) -> String? = { l, t, r, b, scale ->
            port.reread(l, t, r, b, scale)
        }
        val lines = rawLines.flatMap { line ->
            // Never a sentence: a highlighted word in one is another colour,
            // and with it a little taller or shorter (「イベント」 in a guide).
            // Nor one with figures: a skill's description sets its numbers in
            // blue and larger, and 「…攻撃速度を30.6%増加…」 was cut before them.
            line.bounds?.takeIf { line.text.none { c -> c in GameLayout.SENTENCE_MARKS || c.isDigit() } }?.let { refiner.atTypeChange(pixels, line.text, it, rereadPart) }
                ?: separated(line)
        }.mapNotNull { (text, read) ->
            if (text.isBlank()) return@mapNotNull null
            // A title's accent bar read as 「一」 before a kanji: 「一技術革命+」.
            val unbarred = if (text.length >= 3 && text[0] == '一' && colouredMarkInside(pixels, read) != null) text.drop(1) else text
            val (unmarked, unmarkedBox) = refiner.withoutLeadingIcon(pixels, GameLayout.withKatakanaRestored(GameLayout.withoutStrayStroke(unbarred)), onItsPanel(pixels, read), reread = rereadPart)
            val (kept, bounds) = withoutTail(pixels, unmarked, unmarkedBox)
            if (kept.isBlank()) return@mapNotNull null
            GameLine(kept, bounds, backdropError(pixels, width, height, bounds), typeHeight(pixels, bounds))
        }
        // Only a speaker's row is cut by colour: a name and its affiliation
        // sit over a line of dialogue. A label over a progress bar has its
        // halves on different colours of bar, and 「ダウンロード中」 came back
        // cut in two and translated as "down" and "loading".
        val around = lines + lastLines
        lines.flatMap { line ->
            if (around.any { it !== line && GameLayout.speaksAbove(line.bounds, it.bounds) }) refiner.splitByColour(pixels, line, rereadPart) else listOf(line)
        }.flatMap(::atDividers).flatMap { atInkGaps(pixels, it) }.flatMap { atIcons(pixels, it) }.map { line ->
            // Split pieces too: a name and its badge are cut apart by colour
            // and the badge's 「④」 came back on the name's piece.
            // Not a kana again: the badge before a name is gone by now, and
            // the name's first letter beside its edge read as a number.
            val (text, box) = refiner.withoutLeadingIcon(pixels, line.text, line.bounds, kana = false, reread = rereadPart)
            if (text == line.text) line else line.copy(text = text, bounds = box)
        }.mapNotNull { line ->
            // Last, on each label alone: two tabs read as one line lost only
            // the first's letter, not the second.
            val whole = refiner.withLostStart(line.text, line.bounds, rereadPart) ?: return@mapNotNull null
            if (whole == line.text) line else line.copy(text = whole)
        }.let(::withBracketedParts).let { refiner.withSentencePiecesJoined(it, rereadPart) }.let(::withWordPiecesJoined).map { refiner.withFiguresReadAgain(it, rereadPart) }.let { refiner.withRowGapsRead(pixels, it, rereadPart) }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        logger.warn(TAG, "recognition failed", failure)
        emptyList()
    }

    companion object {
        const val TAG = "GameText"

        /** How long a word offered for translation stays known: a still screen's readings take turns within it. */
        const val OFFERED_KEPT_MS = 30_000L

        /**
         * Reading parts: below this share of the frame in all; parts this
         * many grid cells apart are separate; an edge is moved at most this
         * share of the frame's height to find blank panel, and blank allows
         * this many stray samples.
         */
        const val PART_AREA_FRACTION = 0.45

        /** A band this tall is a new screen, not a new line: read it whole. */
        const val WHOLE_FRAME_FRACTION = 0.5f
    }
}
