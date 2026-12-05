package com.babel.domain.game

import com.babel.core.model.CoordinateSpace
import com.babel.core.model.TextBounds
import java.io.File

/**
 * One scene as `GameFrameRecorder` (`:platform:game`'s instrumentation) wrote
 * it on the device: what [GameFrameReader] was given for a picture, port by
 * port. The two must change together; the format is described there.
 *
 * Never fills a gap: a lookup that finds nothing is recorded in [problems]
 * and then thrown, and the replay fails on [problems] afterwards (the reader
 * catches a failed recognition as "nothing read", so the throw alone would
 * hide it).
 */
internal class GameRecording private constructor(
    val name: String,
    val width: Int,
    val height: Int,
    val sha256: String,
    val ports: List<PortRecord>,
    private val recognitions: Map<AreaKey, MutableList<Recognition>>,
    private val rereads: Map<RereadKey, MutableList<String?>>,
) {

    data class AreaKey(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        override fun toString() = "($left, $top, $right, $bottom)"
    }

    data class RereadKey(val area: AreaKey, val scale: Int) {
        override fun toString() = "$area x$scale"
    }

    sealed interface Recognition {
        data class Lines(val lines: List<RawRecognisedLine>) : Recognition
        data class Failed(val exception: String, val message: String?) : Recognition
    }

    class PortRecord(
        val id: Int,
        /** True for a reading, false for a withdrawal before reading. */
        val reading: Boolean,
        /** Whether a reading's picture had one taken a moment before; null for a withdrawal. */
        val paired: Boolean?,
        val activeAt: Long,
    ) {
        var grid: IntArray? = null
        val wall = mutableListOf<Long>()
        val mono = mutableListOf<Long>()
        var movedIds: List<String>? = null
        var removedIds: List<String>? = null
    }

    /** Everything a replay looked up and could not find, or read a different number of times. */
    val problems = mutableListOf<String>()

    private val recogniseUsed = HashMap<AreaKey, Int>()
    private val rereadUsed = HashMap<RereadKey, Int>()

    @Synchronized
    fun recognitionFor(port: Int, area: AreaKey): Recognition {
        val list = recognitions[area]
        if (list == null) {
            problems += "port $port: recognise $area was never recorded"
            throw IllegalStateException("not recorded: recognise $area")
        }
        val n = recogniseUsed.merge(area, 1, Int::plus)!!
        return list[minOf(n, list.size) - 1]
    }

    @Synchronized
    fun rereadFor(port: Int, key: RereadKey): String? {
        val list = rereads[key]
        if (list == null) {
            problems += "port $port: reread $key was never recorded"
            throw IllegalStateException("not recorded: reread $key")
        }
        val n = rereadUsed.merge(key, 1, Int::plus)!!
        return list[minOf(n, list.size) - 1]
    }

    companion object {
        const val RERECORD = "Re-record it on the device (docs/systems/game-text.md, \"Replaying the corpus on the computer\")."

        fun parse(file: File): GameRecording {
            val rows = file.readLines(Charsets.UTF_8)
            require(rows.firstOrNull()?.split('\t') == listOf("BABEL-GAME-RECORD", "1")) { "${file.name}: not a version 1 recording. $RERECORD" }
            var at = 1
            fun next(): List<String> {
                require(at < rows.size) { "${file.name}: ends early at line ${at + 1}. $RERECORD" }
                return rows[at++].split('\t')
            }

            val image = next()
            require(image[0] == "image") { "${file.name}: no image line" }
            val name = unesc(image[1])!!
            val width = image[2].toInt()
            val height = image[3].toInt()
            val sha = image[4]

            val ports = ArrayList<PortRecord>()
            val recognitions = LinkedHashMap<AreaKey, MutableList<Recognition>>()
            val rereads = LinkedHashMap<RereadKey, MutableList<String?>>()

            fun port(id: Int) = ports.getOrNull(id) ?: error("${file.name}: line ${at}: unknown port $id")

            while (true) {
                val f = next()
                when (f[0]) {
                    "end" -> break
                    "port" -> {
                        val id = f[1].toInt()
                        require(id == ports.size) { "${file.name}: ports out of order at $id" }
                        ports += PortRecord(
                            id,
                            reading = f[2] == "R",
                            paired = when (f[3]) { "1" -> true; "0" -> false; else -> null },
                            activeAt = f[4].toLong(),
                        )
                    }
                    "grid" -> port(f[1].toInt()).grid = f[2].split(',').filter { it.isNotEmpty() }.map { it.toInt() }.toIntArray()
                    "wall" -> port(f[1].toInt()).wall += f[2].toLong()
                    "mono" -> port(f[1].toInt()).mono += f[2].toLong()
                    "withdrawal" -> port(f[1].toInt()).apply {
                        movedIds = f[2].split(',').filter { it.isNotEmpty() }.map { unesc(it)!! }
                        removedIds = f[3].split(',').filter { it.isNotEmpty() }.map { unesc(it)!! }
                    }
                    "recognise" -> {
                        val area = AreaKey(f[2].toInt(), f[3].toInt(), f[4].toInt(), f[5].toInt())
                        val lines = List(f[6].toInt()) {
                            val l = next()
                            require(l[0] == "line") { "${file.name}: expected line, got ${l[0]}" }
                            val elements = List(l[3].toInt()) {
                                val e = next()
                                require(e[0] == "element") { "${file.name}: expected element, got ${e[0]}" }
                                val symbols = List(e[3].toInt()) {
                                    val s = next()
                                    require(s[0] == "symbol") { "${file.name}: expected symbol, got ${s[0]}" }
                                    RawSymbol(unesc(s[1])!!, bounds(s[2]))
                                }
                                RawElement(unesc(e[1])!!, bounds(e[2]), symbols)
                            }
                            RawRecognisedLine(unesc(l[1])!!, bounds(l[2]), elements)
                        }
                        recognitions.getOrPut(area) { mutableListOf() } += Recognition.Lines(lines)
                    }
                    "recogniseFailed" -> {
                        val area = AreaKey(f[2].toInt(), f[3].toInt(), f[4].toInt(), f[5].toInt())
                        recognitions.getOrPut(area) { mutableListOf() } += Recognition.Failed(unesc(f[6])!!, unesc(f[7]))
                    }
                    "reread" -> {
                        val key = RereadKey(AreaKey(f[2].toInt(), f[3].toInt(), f[4].toInt(), f[5].toInt()), f[6].toInt())
                        rereads.getOrPut(key) { mutableListOf() } += unesc(f[7])
                    }
                    else -> error("${file.name}: unknown record '${f[0]}' at line $at. $RERECORD")
                }
            }
            return GameRecording(name, width, height, sha, ports, recognitions, rereads)
        }

        private fun bounds(s: String): TextBounds? {
            if (s == "\\0") return null
            val p = s.split(',')
            return TextBounds(p[0].toInt(), p[1].toInt(), p[2].toInt(), p[3].toInt(), CoordinateSpace.valueOf(p[4]))
        }

        fun unesc(s: String): String? {
            if (s == "\\0") return null
            if ('\\' !in s) return s
            val b = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        '\\' -> b.append('\\')
                        't' -> b.append('\t')
                        'n' -> b.append('\n')
                        'r' -> b.append('\r')
                        else -> b.append(c).append(s[i + 1])
                    }
                    i += 2
                } else {
                    b.append(c)
                    i++
                }
            }
            return b.toString()
        }
    }
}
