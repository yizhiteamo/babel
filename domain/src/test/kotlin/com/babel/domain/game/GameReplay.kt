package com.babel.domain.game

import com.babel.core.common.BabelLogger
import com.babel.core.model.CoordinateSpace
import com.babel.core.model.TextBounds
import com.babel.domain.acquisition.TextSourceEvent
import com.babel.domain.game.GameFrameLook.smallOf
import com.babel.domain.game.GameFrameLook.stillBetween
import com.babel.domain.game.GameFrameLook.stillPieceByPiece
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.io.File
import java.security.MessageDigest
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * Replays one recorded scene (`GameRecording`) through [GameFrameReader] on
 * the JVM: the picture is decoded from the same PNG and checked against the
 * recorded checksum first, then each recorded port is run in the order it was
 * handed to the reader, serving what the device's recogniser, grid and clocks
 * gave. Nothing is guessed: see [GameRecording].
 */
internal class GameReplay(private val recording: GameRecording, picture: File) {

    class Decoded(val pixels: ArrayFramePixels, val sha256: String)

    val decoded: Decoded = decode(picture)

    /** What [GameFrameReader.withdrawReplaced] returned, per recorded port, that is not what the device saw. */
    val withdrawalMismatches = mutableListOf<String>()

    /** Withdrawals that returned something, by port. Still screens should have none. */
    val nonEmptyWithdrawals = mutableListOf<String>()

    /** Number of `reread` calls made through this replay's ports. */
    var rereadCalls = 0
        private set

    val pictureMatches: Boolean get() = decoded.sha256 == recording.sha256 &&
        decoded.pixels.width == recording.width && decoded.pixels.height == recording.height

    private inner class ReplayPort(private val record: GameRecording.PortRecord) : GameFramePort {
        private var wallAt = 0
        private var monoAt = 0

        override val pixels: FramePixels get() = decoded.pixels

        override fun grid(): IntArray = record.grid
            ?: run {
                recording.problems += "port ${record.id}: grid() was never recorded"
                throw IllegalStateException("not recorded: grid() of port ${record.id}")
            }

        override suspend fun recognise(left: Int, top: Int, right: Int, bottom: Int): List<RawRecognisedLine> =
            when (val r = recording.recognitionFor(record.id, GameRecording.AreaKey(left, top, right, bottom))) {
                is GameRecording.Recognition.Lines -> r.lines
                is GameRecording.Recognition.Failed -> throw IllegalStateException("${r.exception}: ${r.message}")
            }

        override suspend fun reread(left: Int, top: Int, right: Int, bottom: Int, scale: Int): String? {
            rereadCalls += 1
            return recording.rereadFor(record.id, GameRecording.RereadKey(GameRecording.AreaKey(left, top, right, bottom), scale))
        }

        override fun currentTimeMillis(): Long {
            if (wallAt >= record.wall.size) {
                recording.problems += "port ${record.id}: wall clock read ${wallAt + 1} times, recorded ${record.wall.size}"
                return record.wall.lastOrNull() ?: 0L
            }
            return record.wall[wallAt++]
        }

        override fun elapsedRealtimeMs(): Long {
            if (monoAt >= record.mono.size) {
                recording.problems += "port ${record.id}: monotonic clock read ${monoAt + 1} times, recorded ${record.mono.size}"
                return record.mono.lastOrNull() ?: 0L
            }
            return record.mono[monoAt++]
        }

        fun checkClocksUsedUp() {
            if (wallAt != record.wall.size) recording.problems += "port ${record.id}: wall clock read $wallAt times, recorded ${record.wall.size}"
            if (monoAt != record.mono.size) recording.problems += "port ${record.id}: monotonic clock read $monoAt times, recorded ${record.mono.size}"
        }
    }

    /**
     * Runs every recorded port through [reader] with [packageName], in the
     * order they were handed over. [inspect] is set on the reader by the caller.
     */
    suspend fun run(reader: GameFrameReader, packageName: String) {
        val first = recording.ports.firstOrNull() ?: return
        reader.activeAt = first.activeAt
        val window = TextBounds(0, 0, decoded.pixels.width, decoded.pixels.height, CoordinateSpace.SCREEN)
        // Every picture of a scene is the same picture, so the small copies the
        // device compared are equal too.
        val small = smallOf(decoded.pixels)
        for (record in recording.ports) {
            // Only reading ports run sequentially on the consumer coroutine and
            // read activeAt (for wholeEvery); withdrawal ports may have run
            // concurrently on the capture coroutine before the prior read finished.
            if (record.reading && reader.activeAt != record.activeAt) {
                recording.problems += "port ${record.id}: activeAt is ${reader.activeAt}, recorded ${record.activeAt}"
            }
            val port = ReplayPort(record)
            if (record.reading) {
                val before = if (record.paired == true) small else null
                reader.readOne(
                    port, window, packageName,
                    stillOnScreen = { line -> stillBetween(before, small, line.bounds) },
                    stillInPieces = { box, piece -> before?.let { stillPieceByPiece(it, small, box, piece) } },
                    // Valid for still scenes only: every frame in a recording is the same picture.
                    unchangedSince = { true },
                )
            } else {
                val withdrawal = reader.withdrawReplaced(port)
                val moved = withdrawal.moved.map { it.id.value }
                val removed = withdrawal.removed.map { it.value }
                if (moved.isNotEmpty() || removed.isNotEmpty()) {
                    nonEmptyWithdrawals += "port ${record.id}: moved ${moved.size}, removed ${removed.size}"
                }
                if (moved != record.movedIds.orEmpty() || removed != record.removedIds.orEmpty()) {
                    withdrawalMismatches += "port ${record.id}: replay moved ${moved.size}/removed ${removed.size}, " +
                        "recorded moved ${record.movedIds.orEmpty().size}/removed ${record.removedIds.orEmpty().size}"
                }
            }
            port.checkClocksUsedUp()
        }
    }

    companion object {
        fun decode(picture: File): Decoded {
            val image = ImageIO.read(picture) ?: error("${picture.name}: not an image ImageIO can read")
            val w = image.width
            val h = image.height
            val data = IntArray(w * h)
            val buffer = image.raster.dataBuffer
            when {
                image.type == BufferedImage.TYPE_4BYTE_ABGR && buffer is DataBufferByte && buffer.offset == 0 && buffer.data.size == w * h * 4 -> {
                    val buf = buffer.data
                    var j = 0
                    for (i in data.indices) {
                        val a = buf[j].toInt() and 0xFF
                        val b = buf[j + 1].toInt() and 0xFF
                        val g = buf[j + 2].toInt() and 0xFF
                        val r = buf[j + 3].toInt() and 0xFF
                        data[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
                        j += 4
                    }
                }
                image.type == BufferedImage.TYPE_3BYTE_BGR && buffer is DataBufferByte && buffer.offset == 0 && buffer.data.size == w * h * 3 -> {
                    val buf = buffer.data
                    var j = 0
                    for (i in data.indices) {
                        val b = buf[j].toInt() and 0xFF
                        val g = buf[j + 1].toInt() and 0xFF
                        val r = buf[j + 2].toInt() and 0xFF
                        data[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        j += 3
                    }
                }
                else -> image.getRGB(0, 0, w, h, data, 0, w)
            }
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = ByteArray(w * 4)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val p = data[y * w + x]
                    bytes[x * 4] = (p ushr 24).toByte()
                    bytes[x * 4 + 1] = (p ushr 16).toByte()
                    bytes[x * 4 + 2] = (p ushr 8).toByte()
                    bytes[x * 4 + 3] = p.toByte()
                }
                digest.update(bytes)
            }
            return Decoded(ArrayFramePixels(w, h, data), digest.digest().joinToString("") { "%02x".format(it) })
        }

        /** Collects what [reader] emits, in order, for as long as [scope] runs. */
        fun collect(reader: GameFrameReader, scope: CoroutineScope, into: MutableList<TextSourceEvent>) =
            scope.launch(start = CoroutineStart.UNDISPATCHED) { reader.events().collect { into += it } }

        suspend fun drain() = yield()

        fun newReader() = GameFrameReader(BabelLogger.NoOp)
    }
}
