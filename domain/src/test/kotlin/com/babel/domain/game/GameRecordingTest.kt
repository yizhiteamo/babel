package com.babel.domain.game

import com.babel.core.model.CoordinateSpace
import com.babel.core.model.TextBounds
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class GameRecordingTest {

    private fun writeSolidPng(dir: File, name: String, width: Int, height: Int, rgb: Int): File {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val row = IntArray(width) { rgb }
        for (y in 0 until height) image.setRGB(0, y, width, 1, row, 0, width)
        val file = File(dir, name)
        ImageIO.write(image, "png", file)
        return file
    }

    @Test
    fun `lookup returns recorded entries in order then repeats last and records problems on missing keys`() {
        val dir = createTempDirectory("game-rec-lookup").toFile()
        try {
            val png = writeSolidPng(dir, "scene.png", 64, 32, 0xFF202020.toInt())
            val sha = GameReplay.decode(png).sha256
            val recFile = File(dir, "scene.rec")
            recFile.writeText(
                """
                BABEL-GAME-RECORD	1
                image	scene	64	32	$sha
                port	0	R	0	1000
                recognise	0	0	0	64	32	1
                line	first	10,4,50,24,SCREEN	1
                element	first	10,4,50,24,SCREEN	1
                symbol	f	10,4,20,24,SCREEN
                recognise	0	0	0	64	32	1
                line	second	10,4,50,24,SCREEN	0
                reread	0	10	4	50	24	2	alpha
                reread	0	10	4	50	24	2	\0
                end
                """.trimIndent() + "\n",
                Charsets.UTF_8,
            )
            val rec = GameRecording.parse(recFile)
            val area = GameRecording.AreaKey(0, 0, 64, 32)
            val r1 = rec.recognitionFor(0, area) as GameRecording.Recognition.Lines
            val r2 = rec.recognitionFor(0, area) as GameRecording.Recognition.Lines
            val r3 = rec.recognitionFor(0, area) as GameRecording.Recognition.Lines
            assertEquals("first", r1.lines.single().text)
            assertEquals(TextBounds(10, 4, 20, 24, CoordinateSpace.SCREEN), r1.lines.single().elements.single().symbols.single().bounds)
            assertEquals("second", r2.lines.single().text)
            assertEquals("second", r3.lines.single().text)

            val rereadKey = GameRecording.RereadKey(GameRecording.AreaKey(10, 4, 50, 24), 2)
            assertEquals("alpha", rec.rereadFor(0, rereadKey))
            assertEquals(null, rec.rereadFor(0, rereadKey))
            assertEquals(null, rec.rereadFor(0, rereadKey))
            assertTrue(rec.problems.isEmpty())

            // Unrecorded parameters never guess or return null: they record a problem and throw.
            assertFailsWith<IllegalStateException> {
                rec.recognitionFor(0, GameRecording.AreaKey(1, 2, 3, 4))
            }
            assertFailsWith<IllegalStateException> {
                rec.rereadFor(0, GameRecording.RereadKey(GameRecording.AreaKey(1, 2, 3, 4), 1))
            }
            assertEquals(2, rec.problems.size)
            assertTrue(rec.problems[0].contains("(1, 2, 3, 4)"))
            assertTrue(rec.problems[1].contains("(1, 2, 3, 4) x1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `replay detects pixel checksum mismatch missing recognise and clock count mismatch`() = runBlocking {
        val dir = createTempDirectory("game-rec-mismatch").toFile()
        try {
            val png = writeSolidPng(dir, "scene.png", 64, 32, 0xFFEEEEEE.toInt())
            val decoded = GameReplay.decode(png)
            val grid = IntArray(GameFrameLook.GRID_COLUMNS * GameFrameLook.GRID_ROWS) { 238 }.joinToString(",")

            // 1. Pixel checksum mismatch fails pictureMatches check.
            val badShaFile = File(dir, "badsha.rec")
            badShaFile.writeText(
                "BABEL-GAME-RECORD\t1\nimage\tscene\t64\t32\t${"0".repeat(64)}\nend\n",
                Charsets.UTF_8,
            )
            assertFalse(GameReplay(GameRecording.parse(badShaFile), png).pictureMatches)

            // 2. Missing recognise area + mismatched wall clock count are both recorded in problems.
            val missingFile = File(dir, "missing.rec")
            missingFile.writeText(
                listOf(
                    "BABEL-GAME-RECORD\t1",
                    "image\tscene\t64\t32\t${decoded.sha256}",
                    "port\t0\tR\t0\t1000",
                    "grid\t0\t$grid",
                    "wall\t0\t5000",
                    "wall\t0\t5001",
                    "mono\t0\t1005",
                    "end",
                ).joinToString("\n") + "\n",
                Charsets.UTF_8,
            )
            val rec = GameRecording.parse(missingFile)
            val replay = GameReplay(rec, png)
            assertTrue(replay.pictureMatches)
            replay.run(GameReplay.newReader(), "test")
            assertTrue(rec.problems.any { "recognise (0, 0, 64, 32) was never recorded" in it })
            assertTrue(rec.problems.any { "wall clock read" in it && "recorded 2" in it })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `replay detects activeAt mismatch before a port`() = runBlocking {
        val dir = createTempDirectory("game-rec-active-at").toFile()
        try {
            val png = writeSolidPng(dir, "scene.png", 64, 32, 0xFFEEEEEE.toInt())
            val decoded = GameReplay.decode(png)
            val grid = IntArray(GameFrameLook.GRID_COLUMNS * GameFrameLook.GRID_ROWS) { 238 }.joinToString(",")
            val recFile = File(dir, "active-at.rec")
            recFile.writeText(
                listOf(
                    "BABEL-GAME-RECORD\t1",
                    "image\tscene\t64\t32\t${decoded.sha256}",
                    "port\t0\tR\t0\t1000",
                    "grid\t0\t$grid",
                    "wall\t0\t5000",
                    "wall\t0\t5001",
                    "wall\t0\t5002",
                    "wall\t0\t5003",
                    "wall\t0\t5004",
                    "wall\t0\t5005",
                    "mono\t0\t1005",
                    "recognise\t0\t0\t0\t64\t32\t0",
                    "port\t1\tR\t0\t9999",
                    "grid\t1\t$grid",
                    "wall\t1\t5500",
                    "wall\t1\t5501",
                    "wall\t1\t5502",
                    "wall\t1\t5503",
                    "wall\t1\t5504",
                    "wall\t1\t5505",
                    "mono\t1\t1505",
                    "end",
                ).joinToString("\n") + "\n",
                Charsets.UTF_8,
            )
            val rec = GameRecording.parse(recFile)
            val replay = GameReplay(rec, png)
            assertTrue(replay.pictureMatches)
            replay.run(GameReplay.newReader(), "test")
            assertTrue(
                rec.problems.any { "port 1" in it && "activeAt" in it && "1000" in it && "9999" in it },
                "expected activeAt mismatch problem, got ${rec.problems}",
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
