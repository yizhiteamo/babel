package com.babel.platform.game

import android.graphics.Bitmap
import android.os.SystemClock
import com.babel.core.common.BabelLogger
import com.babel.core.model.CoordinateSpace
import com.babel.core.model.TextBounds
import com.babel.core.model.TextSourceType
import com.babel.domain.acquisition.TextSourceEvent
import com.babel.domain.game.CapturePace
import com.babel.domain.game.FramePixels
import com.babel.domain.game.GameFrameLook.GRID_COLUMNS
import com.babel.domain.game.GameFrameLook.GRID_ROWS
import com.babel.domain.game.GameFrameLook.lumaGridOf
import com.babel.domain.game.GameFrameLook.smallOf
import com.babel.domain.game.GameFrameLook.stillBetween
import com.babel.domain.game.GameFrameLook.stillPieceByPiece
import com.babel.domain.game.GameFramePort
import com.babel.domain.game.GameFrameReader
import com.babel.domain.game.GameLine
import com.babel.domain.game.GameLineRefiner.Companion.MIN_PIECE_PX
import com.babel.domain.game.GamePanelSampler.backdropOf
import com.babel.domain.game.GameSceneSession
import com.babel.domain.game.GameTextScanner
import com.babel.domain.game.RawElement
import com.babel.domain.game.RawRecognisedLine
import com.babel.domain.game.RawSymbol
import com.babel.domain.game.SmallFrame
import com.babel.domain.game.ThermalLevel
import com.babel.platform.screen.ScreenFrameSource
import com.babel.platform.screen.TapForwarder
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Game text: one window screenshot per call, read whole, settled line by line.
 *
 * Every step is one of the spikes' findings (`docs/notes/v3.md`):
 *
 * - the picture is of the game's **window**, so Babel's own translations are
 *   not in it and the next line can be read while the last is still covered;
 * - the recogniser is ML Kit's general model — game text is horizontal print,
 *   read at 150–430ms a frame;
 * - what happens after recognition (band/part selection, post-OCR splitting,
 *   dialogue filtering, line settling and withdrawal) runs in [GameFrameReader]
 *   behind [GameFramePort];
 * - a line is published only when two frames agree (`StableLines`), which
 *   waits out a typewriter line and an animated backdrop alike.
 *
 * Text is never logged — counts, sizes and times only (`docs/systems/privacy.md`).
 */
@Singleton
class GameTextSource @Inject constructor(
    private val frames: ScreenFrameSource,
    private val logger: BabelLogger,
    private val taps: TapForwarder? = null,
    private val heat: ThermalLevels? = null,
    private val pace: CapturePace = CapturePace(),
) : GameTextScanner {

    override val sourceType: TextSourceType = TextSourceType.GAME

    private val reader = GameFrameReader(logger, pace)

    override fun events(): Flow<TextSourceEvent> = reader.events()

    /** The game the last reading was of; see [read]. */
    private var lastPackage: String? = null

    private val recognizer by lazy {
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    }

    override suspend fun read(
        windowId: Int,
        windowBounds: TextBounds,
        packageName: String,
        stillWanted: () -> Boolean,
    ) = coroutineScope {
        // Another game, another start: the script votes and everything
        // remembered are this game's alone. Carried over from Blue Archive,
        // its kana votes had Shattered Pixel Dungeon's own Chinese menu read
        // as Japanese kanji, sent, and drawn back over itself — misread
        // (「排行榜」 as 「排行务」).
        if (packageName != lastPackage) {
            if (lastPackage != null) clear()
            lastPackage = packageName
        }
        // Pictures are taken all along, as fast as the platform allows, and
        // each is looked at at once for translations whose place it no longer
        // shows ([GameFrameReader.withdrawReplaced]); the recogniser reads the
        // latest one when it is free. Taken while the last was read and read
        // after, a picture was up to 1.6 s old — a list flung under its
        // translations kept them for 2.4 s, and the reading after it was of a
        // list still moving.
        val latest = java.util.concurrent.atomic.AtomicReference<Shot?>(null)
        val fresh = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        val taking = launch {
            var before: SmallFrame? = null
            var beforeAt = 0L
            var takenAt = 0L
            reader.activeAt = SystemClock.elapsedRealtime()
            while (stillWanted()) {
                // While the recogniser is busy, not as fast as the platform
                // allows: each picture is 18 MB, and taken three times a
                // second beside a reading, readings slowed by a third. Idle,
                // at once: Fate/Grand Order's band reads take 200 ms, and held
                // to one picture a second its lines settled a second later.
                // And slower once nothing has happened for a while
                // ([CapturePace]); a touch anywhere ends the wait at once, the
                // screen being about to change.
                val hot = heat?.level() ?: ThermalLevel.NONE
                reader.heatLevel = hot
                while (true) {
                    val now = SystemClock.elapsedRealtime()
                    taps?.lastTouchAt?.let { if (it > reader.activeAt) reader.activeAt = it }
                    gapMs = pace.gapMs(now - reader.activeAt, hot)
                    if (now - takenAt >= maxOf(gapMs, if (reading) WATCH_INTERVAL_MS else 0L)) break
                    kotlinx.coroutines.delay(WATCH_POLL_MS)
                }
                takenAt = SystemClock.elapsedRealtime()
                val frame = frames.windowFrame(windowId) ?: continue
                val watchFrom = SystemClock.elapsedRealtime()
                duty.frames.incrementAndGet()
                duty.captureMs.addAndGet(watchFrom - takenAt)
                duty.logIfDue()
                runCatching {
                    val port = tapped(portOf(frame), paired = null)
                    val withdrawal = reader.withdrawReplaced(port)
                    tapWithdrawal?.invoke(port, withdrawal)
                }
                val small = smallOf(BitmapFramePixels(frame))
                duty.watchMs.addAndGet(SystemClock.elapsedRealtime() - watchFrom)
                newest = small
                // A picture to compare with only if taken a moment before: paced
                // slowly on a still screen, the last one was two seconds old, a
                // tap moved to the next student, and a picture taken mid-slide
                // matched the one from before the tap — the panel stands in the
                // same place on every page — so its skill button's label was
                // taken as still, published where it was mid-slide and drawn
                // out of place.
                val pair = before.takeIf { takenAt - beforeAt <= STILL_PAIR_MS }
                latest.getAndSet(Shot(frame, small, pair))?.frame?.recycle()
                before = small
                beforeAt = takenAt
                fresh.trySend(Unit)
            }
            fresh.close()
        }
        for (signal in fresh) {
            if (!stillWanted()) break
            val shot = latest.getAndSet(null) ?: continue
            reading = true
            val readFrom = System.currentTimeMillis()
            try {
                reader.readOne(
                    tapped(portOf(shot.frame), paired = shot.before != null), windowBounds, packageName,
                    stillOnScreen = { line -> stillBetween(shot.before, shot.small, line.bounds) },
                    stillInPieces = { box, piece -> shot.before?.let { stillPieceByPiece(it, shot.small, box, piece) } },
                    // Taken since: a conversation picked while this one was
                    // read showed the last one's bubbles translated over the
                    // new for a second, published from a picture already gone.
                    unchangedSince = { box -> newest.let { it == null || it === shot.small || stillBetween(shot.small, it, box) } },
                )
            } finally {
                duty.readMs.addAndGet(System.currentTimeMillis() - readFrom)
                reading = false
                shot.frame.recycle()
            }
        }
        taking.cancel()
        runCatching { taking.join() }
        latest.getAndSet(null)?.frame?.recycle()
        Unit
    }

    /**
     * For tests that hold the rules against scenes (`GameCorpusTest`): each
     * frame's reading, what was kept and joined, and what of it is dialogue
     * and speakers. Never set in the app.
     */
    internal var inspect: ((read: List<GameLine>, kept: List<GameLine>, dialogue: Set<GameLine>, speakers: Set<GameLine>, why: Map<GameLine, String>) -> Unit)?
        get() = reader.inspect
        set(value) {
            reader.inspect = value
        }

    /**
     * For tests that record what [GameFrameReader] is given, to replay it on
     * the JVM (`GameFrameRecorder`, `docs/systems/game-text.md`): wraps each
     * frame's port before it is handed on. [paired] is whether a reading's
     * picture had one taken a moment before to compare with, null for the
     * port of a withdrawal before reading; [activeAt] is the reader's value
     * as the port is handed on. Never set in the app.
     */
    internal var tapPort: ((port: GameFramePort, paired: Boolean?, activeAt: Long) -> GameFramePort)? = null

    /** For the same tests: what each withdrawal before reading returned, with the port it was given. Never set in the app. */
    internal var tapWithdrawal: ((port: GameFramePort, withdrawal: GameSceneSession.Withdrawal) -> Unit)? = null

    private fun tapped(port: GameFramePort, paired: Boolean?): GameFramePort =
        tapPort?.invoke(port, paired, reader.activeAt) ?: port

    /**
     * What game mode spent in the last minute, logged once a minute: the
     * measure for heat and battery (`docs/notes/v3.md`, criterion 6).
     * Counts and times only.
     */
    private inner class Duty {
        val frames = java.util.concurrent.atomic.AtomicInteger()
        val ocrMs = java.util.concurrent.atomic.AtomicLong()
        val captureMs = java.util.concurrent.atomic.AtomicLong()
        val watchMs = java.util.concurrent.atomic.AtomicLong()
        val readMs = java.util.concurrent.atomic.AtomicLong()
        private val since = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())

        suspend fun <T> timed(block: suspend () -> T): T {
            val start = System.currentTimeMillis()
            try {
                return block()
            } finally {
                ocrMs.addAndGet(System.currentTimeMillis() - start)
            }
        }

        fun logIfDue() {
            val now = System.currentTimeMillis()
            val from = since.get()
            if (now - from < DUTY_EVERY_MS || !since.compareAndSet(from, now)) return
            val stats = reader.stats
            logger.info(
                TAG,
                "duty ${(now - from) / 1000}s: frames ${frames.getAndSet(0)}, reads " +
                    GameFrameReader.Stats.KINDS.indices.joinToString(" ") { "${GameFrameReader.Stats.KINDS[it]}=${stats.reads[it].getAndSet(0)}" } +
                    ", capture ${captureMs.getAndSet(0)}ms, watch ${watchMs.getAndSet(0)}ms, read ${readMs.getAndSet(0)}ms" +
                    " (ocr ${ocrMs.getAndSet(0)}ms), published ${stats.published.getAndSet(0)}, " +
                    "withdrawn ${stats.withdrawn.getAndSet(0)}, moved ${stats.moved.getAndSet(0)}; " +
                    "gap ${gapMs}ms, thermal ${heat?.level()}, battery ${heat?.batteryCelsius()}°C",
            )
        }
    }

    private val duty = Duty()

    /** The gap between pictures [CapturePace] last set, for the log. */
    @Volatile
    private var gapMs = 0L

    /** Whether the recogniser is at work on a picture; see [read]. */
    @Volatile
    private var reading = false

    /** The small copy of the newest picture taken, read or not. */
    @Volatile
    private var newest: SmallFrame? = null

    /** A picture, a small copy of its brightness, and the small copy of the picture taken before it. */
    private class Shot(val frame: Bitmap, val small: SmallFrame, val before: SmallFrame?)

    private fun portOf(frame: Bitmap): GameFramePort = object : GameFramePort {
        override val pixels: FramePixels = BitmapFramePixels(frame)
        override fun grid(): IntArray = gridOf(frame)
        override suspend fun recognise(left: Int, top: Int, right: Int, bottom: Int): List<RawRecognisedLine> =
            recogniseRaw(frame, left, top, right, bottom)
        override suspend fun reread(left: Int, top: Int, right: Int, bottom: Int, scale: Int): String? =
            reread(frame, left, top, right, bottom, scale)
        override fun currentTimeMillis(): Long = System.currentTimeMillis()
        override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
    }

    /** Mean brightness of a [GRID_COLUMNS] x [GRID_ROWS] grid, for `ChangedBand`. */
    private fun gridOf(frame: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(frame, GRID_COLUMNS, GRID_ROWS, true)
        val pixels = IntArray(GRID_COLUMNS * GRID_ROWS)
        small.getPixels(pixels, 0, GRID_COLUMNS, 0, 0, GRID_COLUMNS, GRID_ROWS)
        if (small !== frame) small.recycle()
        return lumaGridOf(pixels)
    }

    override suspend fun clear() {
        reader.clear()
    }

    override suspend fun release() {
        runCatching { recognizer.close() }
    }

    private suspend fun recogniseRaw(
        frame: Bitmap,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ): List<RawRecognisedLine> {
        val whole = top == 0 && bottom == frame.height && left == 0 && right == frame.width
        val part = if (whole) frame else Bitmap.createBitmap(frame, left, top, right - left, bottom - top)
        val result = try {
            duty.timed { recognizer.process(InputImage.fromBitmap(part, 0)).await() }
        } finally {
            if (part !== frame) part.recycle()
        }
        fun onFrame(box: android.graphics.Rect) = TextBounds(box.left + left, box.top + top, box.right + left, box.bottom + top, CoordinateSpace.SCREEN)
        fun rawLine(line: com.google.mlkit.vision.text.Text.Line) = RawRecognisedLine(
            text = line.text,
            bounds = line.boundingBox?.let(::onFrame),
            elements = line.elements.map { e ->
                RawElement(
                    text = e.text,
                    bounds = e.boundingBox?.let(::onFrame),
                    symbols = e.symbols.map { s -> RawSymbol(s.text, s.boundingBox?.let(::onFrame)) },
                )
            },
        )
        return result.textBlocks.flatMap { it.lines }.map(::rawLine)
    }

    /** What the recogniser reads in columns [left, right) on a margin of their own backdrop, scaled; null when it fails. */
    private suspend fun reread(frame: Bitmap, left: Int, top: Int, right: Int, bottom: Int, scale: Int = 1): String? {
        val l = left.coerceAtLeast(0)
        val r = right.coerceAtMost(frame.width)
        if (r - l < MIN_PIECE_PX || bottom <= top) return null
        val crop = padded(frame, l, top, r, bottom, pad = (bottom - top) / 4)
        val sized = if (scale == 1) crop else Bitmap.createScaledBitmap(crop, crop.width * scale, crop.height * scale, true)
        return try {
            duty.timed { recognizer.process(InputImage.fromBitmap(sized, 0)).await() }.text.replace("\n", "").trim()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            null
        } finally {
            if (sized !== crop) sized.recycle()
            crop.recycle()
        }
    }

    /**
     * Columns [left, right) of [frame], with a margin of the piece's own
     * backdrop around them. A margin taken from the frame reached into the
     * next piece and read its edge: 「アコ,」, 「|風紀委員会」, 「1風紀委員会」.
     */
    private fun padded(frame: Bitmap, left: Int, top: Int, right: Int, bottom: Int, pad: Int): Bitmap {
        val t = (top - pad).coerceAtLeast(0)
        val btm = (bottom + pad).coerceAtMost(frame.height)
        val piece = Bitmap.createBitmap(frame, left, t, right - left, btm - t)
        val w = max(right - left + 2 * pad, MIN_RECOGNISABLE_PX)
        val h = max(btm - t, MIN_RECOGNISABLE_PX)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        canvas.drawColor(backdropOf(BitmapFramePixels(piece)))
        canvas.drawBitmap(piece, ((w - piece.width) / 2).toFloat(), ((h - piece.height) / 2).toFloat(), null)
        piece.recycle()
        return out
    }

    private companion object {
        const val TAG = "GameText"

        /**
         * ML Kit refuses anything under 32 px a side, and the refusal used to
         * throw out of the whole frame's reading — measured, 43 frames of a
         * story scene read as nothing. A margin of the frame around the piece
         * clears that and keeps the glyphs' edges.
         */
        const val MIN_RECOGNISABLE_PX = 32

        /** Two pictures this close in time can say a line stood still; the platform takes one every ~350 ms. */
        const val STILL_PAIR_MS = 800L

        /** How often a picture is taken to watch for translations to withdraw, at most. */
        const val WATCH_INTERVAL_MS = 1000L
        const val WATCH_POLL_MS = 30L

        /** How often what game mode spent is logged. */
        const val DUTY_EVERY_MS = 60_000L
    }
}
