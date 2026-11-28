package com.babel.domain.game

import com.babel.core.model.CoordinateSpace
import com.babel.core.model.TextBounds
import com.babel.domain.game.GameFrameLook.GRID_COLUMNS
import com.babel.domain.game.GameFrameLook.GRID_ROWS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GameSceneSessionTest {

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

    @Test
    fun `script and kana votes accumulate decay at 0_98 and resist single-frame Latin shouts`() {
        val session = GameSceneSession()
        assertNull(session.otherScript)
        assertEquals(0.0, session.kanaVotes)

        // Enough Japanese characters (>= MIN_SCRIPT_LETTERS) establishes otherScript = true.
        val jpLines = listOf(
            GameLine("こんにちは、今日もいい天気ですね。", box(80, 400, 620, 440), backdropError = 2.0, typeHeight = 32),
            GameLine("ノーマルスキル決定的な手がかり", box(80, 460, 620, 500), backdropError = 2.0, typeHeight = 32),
        )
        session.updateScriptAndSelect(jpLines, frameHeight = 720, frameWidth = 1280)
        assertEquals(true, session.otherScript)
        val initialKana = session.kanaVotes
        val initialOther = session.otherVotes
        assertTrue(initialKana > 15.0)
        assertTrue(initialOther >= GameLayout.MIN_SCRIPT_LETTERS)

        // Empty frame decays all three vote counters by SCRIPT_VOTE_DECAY (0.98).
        session.updateScriptAndSelect(emptyList(), frameHeight = 720, frameWidth = 1280)
        assertEquals(initialKana * GameSceneSession.SCRIPT_VOTE_DECAY, session.kanaVotes, 1e-9)
        assertEquals(initialOther * GameSceneSession.SCRIPT_VOTE_DECAY, session.otherVotes, 1e-9)
        assertEquals(0.0, session.latinVotes, 1e-9)
        assertEquals(true, session.otherScript)

        // A single frame of a Latin shout ("What is going on?!") adds Latin votes without flipping otherScript.
        val shout = listOf(GameLine("What is going on?!", box(200, 520, 760, 560), backdropError = 2.0, typeHeight = 32))
        session.updateScriptAndSelect(shout, frameHeight = 720, frameWidth = 1280)
        assertEquals(true, session.otherScript)
        assertEquals(13.0, session.latinVotes, 1e-9)
    }

    @Test
    fun `keepUnchanged reuses still lines but drops lines that grew or split into pieces`() {
        val session = GameSceneSession()
        val lineBox = box(40, 40, 240, 80)
        val panelFrame = frameOf(360, 140) { x, y ->
            if (x in 48..220 && y in 52..65 && (x % 4) < 2) grey(30) else grey(240)
        }
        val original = GameLine("先生、おはようございます。", lineBox, backdropError = 2.0, typeHeight = 28)

        // First frame records the look of original.
        assertEquals(listOf(original), session.keepUnchanged(panelFrame, emptyList(), listOf(original)))

        // Unchanged pixels with a noisy OCR reading inside the same bounds keeps original.
        val noisy = original.copy(text = "先生、おはようございま")
        assertEquals(listOf(original), session.keepUnchanged(panelFrame, listOf(original), listOf(noisy)))

        // Typewriter growth extending beyond outer.right + slack (240 + 20 = 260) replaces original.
        val grown = GameLine("先生、おはようございます。今日もよろしくお願いします。", box(40, 40, 320, 80), backdropError = 2.0, typeHeight = 28)
        assertEquals(listOf(grown), session.keepUnchanged(panelFrame, listOf(original), listOf(grown)))

        // Re-seed original look, then verify a reading split into >= 2 pieces inside original's bounds replaces original.
        session.keepUnchanged(panelFrame, emptyList(), listOf(original))
        val pieceA = GameLine("アコ", box(40, 40, 110, 80), backdropError = 2.0, typeHeight = 28)
        val pieceB = GameLine("風紀委員会", box(120, 40, 240, 80), backdropError = 2.0, typeHeight = 24)
        assertEquals(listOf(pieceA, pieceB), session.keepUnchanged(panelFrame, listOf(original), listOf(pieceA, pieceB)))
    }

    @Test
    fun `dialogue memory remembers conversation places and chat columns expires by injected time and clears on scene change`() {
        val session = GameSceneSession()
        val plainPanel = frameOf(1280, 720) { _, _ -> grey(240) }
        val dialogueBox = box(200, 520, 900, 565)

        // 1. Frame at t = 10_000 ms with speaker + sentence establishes a conversation place; inspect hook receives reasons.
        val speaker = GameLine("リン", box(200, 465, 290, 505), backdropError = 2.0, typeHeight = 34)
        val sentence = GameLine("連邦生徒会へようこそ、先生。", dialogueBox, backdropError = 2.0, typeHeight = 34)
        val raw1 = listOf(speaker, sentence)
        val sel1 = session.updateScriptAndSelect(raw1, 720, 1280)
        var inspectedDialogue: Set<GameLine>? = null
        val res1 = session.resolveDialogue(plainPanel, raw1, sel1, sceneChanged = false, now = 10_000L) { _, _, d, _, _ ->
            inspectedDialogue = d
        }
        assertTrue(sentence in res1.dialogue)
        assertEquals(res1.dialogue, inspectedDialogue)

        // 2. At t = 20_000 ms (within 60_000 ms), a 4-letter unpunctuated reply in that same box enters dialogue via "place".
        val shortReply = GameLine("もちろん", box(200, 522, 350, 562), backdropError = 2.0, typeHeight = 34)
        val sel2 = session.updateScriptAndSelect(listOf(shortReply), 720, 1280)
        val res2 = session.resolveDialogue(plainPanel, listOf(shortReply), sel2, sceneChanged = false, now = 20_000L)
        assertTrue(shortReply in res2.dialogue)

        // 3. On sceneChanged = true at t = 21_000 ms, conversation places, chatColumns, and senders are cleared immediately.
        val statusLabel = GameLine("基本情報", box(200, 522, 360, 562), backdropError = 2.0, typeHeight = 34)
        val sel3 = session.updateScriptAndSelect(listOf(statusLabel), 720, 1280)
        val res3 = session.resolveDialogue(plainPanel, listOf(statusLabel), sel3, sceneChanged = true, now = 21_000L)
        assertTrue(statusLabel !in res3.dialogue)

        // 4. Hidden speaker "？？？" remembers the line spoken below it until CONVERSATION_KEPT_MS (60_000 ms) elapses.
        val hiddenSpeaker = GameLine("？？？", box(200, 465, 310, 505), backdropError = 2.0, typeHeight = 34)
        val shortUnderHidden = GameLine("待ってくれ", box(200, 522, 380, 562), backdropError = 2.0, typeHeight = 34)
        val raw4 = listOf(hiddenSpeaker, shortUnderHidden)
        val sel4 = session.updateScriptAndSelect(raw4, 720, 1280)
        session.resolveDialogue(plainPanel, raw4, sel4, sceneChanged = false, now = 30_000L)

        // Still remembered at t = 89_000 ms (59 s later), expired at t = 150_001 ms (> 60 s after last refresh).
        val sel5 = session.updateScriptAndSelect(listOf(shortUnderHidden), 720, 1280)
        assertTrue(shortUnderHidden in session.resolveDialogue(plainPanel, listOf(shortUnderHidden), sel5, sceneChanged = false, now = 89_000L).dialogue)
        val sel6 = session.updateScriptAndSelect(listOf(statusLabel), 720, 1280)
        assertTrue(statusLabel !in session.resolveDialogue(plainPanel, listOf(statusLabel), sel6, sceneChanged = false, now = 150_001L).dialogue)

        // 5. Chat column established from 3 separate left-aligned bubbles snaps an indented bubble tail to column.edge - COLUMN_START_SLACK_PX.
        val msg1 = GameLine("こんにちは、先生！", box(260, 140, 560, 180), backdropError = 2.0, typeHeight = 32)
        val msg2 = GameLine("今日はいい天気ですね。", box(260, 240, 620, 280), backdropError = 2.0, typeHeight = 32)
        val msg3 = GameLine("よろしくお願いします。", box(260, 340, 600, 380), backdropError = 2.0, typeHeight = 32)
        val chatRaw = listOf(msg1, msg2, msg3)
        val chatSel = session.updateScriptAndSelect(chatRaw, 720, 1280)
        session.resolveDialogue(plainPanel, chatRaw, chatSel, sceneChanged = false, now = 200_000L)

        val tailedBubble = GameLine("んー", box(244, 440, 320, 480), backdropError = 2.0, typeHeight = 32)
        val aligned = session.alignToChatColumn(tailedBubble, speaker = false)
        assertEquals(260 - GameSceneSession.COLUMN_START_SLACK_PX, aligned.bounds.left)
    }

    @Test
    fun `art mask suppresses unchanged art cells until expiry and selectShown filters stacked kanji buttons while rescuing known labels`() {
        val session = GameSceneSession()
        val gridBefore = IntArray(GRID_COLUMNS * GRID_ROWS) { 40 }
        val gridNow = gridBefore.copyOf().also { it[0] = 180; it[1] = 180 }

        // Whole reading where changed region produced no non-artwork text masks those cells until nowMs + wholeEvery.
        session.updateArtMask(
            read = emptyList(),
            linesBefore = emptyList(),
            lastGridBefore = gridBefore,
            grid = gridNow,
            readParts = listOf(intArrayOf(0, 0, 80, 60)),
            how = "1 parts, 2%",
            frameWidth = 1280,
            frameHeight = 720,
            nowMs = 5_000L,
            wholeEvery = 10_000L,
        )
        val masked = session.seenGrid(gridNow, gridBefore, wholeDue = false, nowMs = 12_000L)
        assertEquals(40, masked[0])
        val expired = session.seenGrid(gridNow, gridBefore, wholeDue = false, nowMs = 15_000L)
        assertEquals(180, expired[0])
        session.clearArtMask()
        assertEquals(180, session.seenGrid(gridNow, gridBefore, wholeDue = false, nowMs = 6_000L)[0])

        assertTrue(GameSceneSession.otherWords("Dr.ロマン", "雷夫"))
        assertFalse(GameSceneSession.otherWords("サポーター", "あサポータ"))

        // selectShown: high-contrast frame (dark ink on light panel so contrastOf >= ACTIVE_CONTRAST and !dimmed).
        val activeFrame = frameOf(800, 600) { x, y ->
            if ((x % 6) < 2 && (y % 6) < 2) grey(20) else grey(245)
        }
        // Stacked button: "スキル" over "成長" is excluded by halfOfButton; translucent known label (backdropError = 22 <= 28) is kept.
        val buttonKana = GameLine("スキル", box(100, 200, 200, 232), backdropError = 2.0, typeHeight = 28)
        val buttonKanji = GameLine("成長", box(105, 236, 195, 268), backdropError = 2.0, typeHeight = 28)
        val translucentKnown = GameLine("レベルアップ", box(320, 200, 500, 234), backdropError = 22.0, typeHeight = 30)
        val lines = listOf(buttonKana, buttonKanji, translucentKnown)
        val (labels, shown) = session.selectShown(
            pixels = activeFrame,
            read = lines,
            kept = emptyList(),
            dialogue = emptySet(),
            knowsLabel = { it == "レベルアップ" },
        )
        assertEquals(setOf(translucentKnown), labels)
        assertEquals(listOf(translucentKnown), shown)
    }

    @Test
    fun `clear resets votes art mask look cache and dialogue memory to initial state`() {
        val session = GameSceneSession()
        val panel = frameOf(1280, 720) { x, y ->
            if (x in 200..600 && y in 520..555 && (x % 4) < 2) grey(25) else grey(240)
        }
        val sentence = GameLine("こんにちは、先生。今日も頑張りましょう。", box(200, 520, 600, 560), backdropError = 2.0, typeHeight = 32)
        session.keepUnchanged(panel, emptyList(), listOf(sentence))
        val selected = session.updateScriptAndSelect(listOf(sentence), 720, 1280)
        session.resolveDialogue(panel, listOf(sentence), selected, sceneChanged = false, now = 5_000L)
        session.updateArtMask(
            read = emptyList(),
            linesBefore = emptyList(),
            lastGridBefore = IntArray(GRID_COLUMNS * GRID_ROWS) { 30 },
            grid = IntArray(GRID_COLUMNS * GRID_ROWS) { 160 },
            readParts = listOf(intArrayOf(0, 0, 100, 80)),
            how = "1 parts, 2%",
            frameWidth = 1280,
            frameHeight = 720,
            nowMs = 5_000L,
            wholeEvery = 10_000L,
        )
        assertEquals(true, session.otherScript)
        assertTrue(session.kanaVotes > 0.0)

        session.clear()

        assertNull(session.otherScript)
        assertEquals(0.0, session.latinVotes)
        assertEquals(0.0, session.kanaVotes)
        assertEquals(0.0, session.otherVotes)
        // Art mask cleared: seenGrid returns current grid values immediately.
        val gBefore = IntArray(GRID_COLUMNS * GRID_ROWS) { 30 }
        val gNow = IntArray(GRID_COLUMNS * GRID_ROWS) { 160 }
        assertEquals(160, session.seenGrid(gNow, gBefore, wholeDue = false, nowMs = 6_000L)[0])
        // Conversation place cleared: short label at sentence's old box is no longer treated as dialogue.
        val shortLabel = GameLine("基本情報", box(200, 520, 340, 560), backdropError = 2.0, typeHeight = 32)
        val selAfter = session.updateScriptAndSelect(listOf(shortLabel), 720, 1280)
        assertTrue(shortLabel !in session.resolveDialogue(panel, listOf(shortLabel), selAfter, sceneChanged = false, now = 6_000L).dialogue)
        // lastLooks cleared: fresh reading at sentence's old box is taken instead of keeping old sentence.
        val freshAtSamePlace = sentence.copy(text = "新しいセリフです。")
        assertEquals(listOf(freshAtSamePlace), session.keepUnchanged(panel, listOf(sentence), listOf(freshAtSamePlace)))
    }
}
