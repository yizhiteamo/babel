package com.babel.platform.game

import android.graphics.Bitmap
import com.babel.core.model.TextBounds
import com.babel.domain.game.FramePixels
import com.babel.domain.game.GameFramePort
import com.babel.domain.game.GameSceneSession
import com.babel.domain.game.RawRecognisedLine
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException

/**
 * Records everything [GameTextSource] hands its reader for one still scene,
 * so the scene can be replayed on the JVM without a device or ML Kit
 * (`docs/systems/game-text.md`, "Replaying the corpus on the computer").
 *
 * Plain text, one record per line, fields separated by tabs. Strings are
 * escaped (`\\`, `\t`, `\n`, `\r`) and `\0` stands for null; bounds are
 * `left,top,right,bottom,SPACE`. The reader is `GameRecording` in `:domain`'s
 * tests; the two must change together.
 *
 * ```
 * BABEL-GAME-RECORD  1
 * image      <name> <width> <height> <sha-256 of the ARGB pixels, big-endian, row by row>
 * port       <id> <W|R> <paired: 1|0|-> <reader's activeAt>    W: withdrawal before reading, R: reading
 * grid       <id> <comma-separated grid>
 * wall       <id> <System.currentTimeMillis() as read through the port>
 * mono       <id> <SystemClock.elapsedRealtime() as read through the port>
 * recognise  <id> <left> <top> <right> <bottom> <lines>, then per line:
 *   line     <text> <bounds> <elements>, then per element:
 *   element  <text> <bounds> <symbols>, then per symbol:
 *   symbol   <text> <bounds>
 * recogniseFailed <id> <left> <top> <right> <bottom> <exception class> <message>
 * reread     <id> <left> <top> <right> <bottom> <scale> <result>
 * withdrawal <id> <moved ids, comma-separated> <removed ids, comma-separated>
 * end
 * ```
 *
 * Clocks are recorded per port — per frame — not as one sequence: a
 * withdrawal and a reading get different ports and, in the app, may run on
 * different coroutines at once. Text is written to the device's own files
 * only; the material stays local (`material-sample/` is never committed).
 */
internal class GameFrameRecorder(name: String, still: Bitmap) {

    private val out = StringBuilder()
    private var nextPort = 0

    init {
        line("BABEL-GAME-RECORD", "1")
        line("image", esc(name), still.width.toString(), still.height.toString(), pixelSha256(still))
    }

    fun attach(source: GameTextSource) {
        source.tapPort = { port, paired, activeAt -> wrap(port, paired, activeAt) }
        source.tapWithdrawal = { port, withdrawal -> withdrawal(port, withdrawal) }
    }

    fun writeTo(file: File) {
        val text = synchronized(this) { out.toString() }
        file.parentFile?.mkdirs()
        file.writeText(text + "end\n")
    }

    @Synchronized
    private fun wrap(port: GameFramePort, paired: Boolean?, activeAt: Long): GameFramePort {
        val id = nextPort++
        val kind = if (paired == null) "W" else "R"
        val pairing = when (paired) {
            true -> "1"
            false -> "0"
            null -> "-"
        }
        line("port", id.toString(), kind, pairing, activeAt.toString())
        return RecordingPort(id, port)
    }

    private fun withdrawal(port: GameFramePort, withdrawal: GameSceneSession.Withdrawal) {
        val id = (port as? RecordingPort)?.id ?: return
        line(
            "withdrawal",
            id.toString(),
            withdrawal.moved.joinToString(",") { esc(it.id.value) },
            withdrawal.removed.joinToString(",") { esc(it.value) },
        )
    }

    private fun line(vararg fields: String) {
        synchronized(this) { out.append(fields.joinToString("\t")).append('\n') }
    }

    private inner class RecordingPort(val id: Int, private val inner: GameFramePort) : GameFramePort {
        override val pixels: FramePixels get() = inner.pixels

        override fun grid(): IntArray = inner.grid().also { line("grid", id.toString(), it.joinToString(",")) }

        override suspend fun recognise(left: Int, top: Int, right: Int, bottom: Int): List<RawRecognisedLine> {
            val lines = try {
                inner.recognise(left, top, right, bottom)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                line(
                    "recogniseFailed", id.toString(), left.toString(), top.toString(), right.toString(), bottom.toString(),
                    esc(failure.javaClass.name), esc(failure.message),
                )
                throw failure
            }
            val block = StringBuilder()
            fun add(vararg fields: String) = block.append(fields.joinToString("\t")).append('\n')
            add("recognise", id.toString(), left.toString(), top.toString(), right.toString(), bottom.toString(), lines.size.toString())
            for (l in lines) {
                add("line", esc(l.text), bounds(l.bounds), l.elements.size.toString())
                for (e in l.elements) {
                    add("element", esc(e.text), bounds(e.bounds), e.symbols.size.toString())
                    for (s in e.symbols) add("symbol", esc(s.text), bounds(s.bounds))
                }
            }
            synchronized(this@GameFrameRecorder) { out.append(block) }
            return lines
        }

        override suspend fun reread(left: Int, top: Int, right: Int, bottom: Int, scale: Int): String? =
            inner.reread(left, top, right, bottom, scale).also {
                line("reread", id.toString(), left.toString(), top.toString(), right.toString(), bottom.toString(), scale.toString(), esc(it))
            }

        override fun currentTimeMillis(): Long = inner.currentTimeMillis().also { line("wall", id.toString(), it.toString()) }

        override fun elapsedRealtimeMs(): Long = inner.elapsedRealtimeMs().also { line("mono", id.toString(), it.toString()) }
    }

    companion object {
        private const val NULL = "\\0"

        fun esc(s: String?): String {
            if (s == null) return NULL
            val b = StringBuilder(s.length)
            for (c in s) {
                when (c) {
                    '\\' -> b.append("\\\\")
                    '\t' -> b.append("\\t")
                    '\n' -> b.append("\\n")
                    '\r' -> b.append("\\r")
                    else -> b.append(c)
                }
            }
            return b.toString()
        }

        fun bounds(b: TextBounds?): String = b?.let { "${it.left},${it.top},${it.right},${it.bottom},${it.space.name}" } ?: NULL

        /** SHA-256 of the bitmap's ARGB pixels, each as four big-endian bytes, row by row. */
        fun pixelSha256(bitmap: Bitmap): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val row = IntArray(bitmap.width)
            val bytes = ByteBuffer.allocate(bitmap.width * 4)
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
                bytes.clear()
                bytes.asIntBuffer().put(row)
                digest.update(bytes.array())
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
