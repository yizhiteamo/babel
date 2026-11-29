package com.babel.domain.game

import com.babel.core.model.CoordinateSpace
import com.babel.core.model.TextBounds
import com.babel.domain.game.GameFrameLook.GRID_COLUMNS
import com.babel.domain.game.GameFrameLook.GRID_ROWS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
    fun `art mask suppresses unchanged art cells until expiry and selectShown filters stacked kanji buttons while rescuing settled labels`() {
        val session = GameSceneSession()
        val gridBefore = IntArray(GRID_COLUMNS * GRID_ROWS) { 40 }
        val gridNow = gridBefore.copyOf().also { it[0] = 180; it[1] = 180 }

        // Changed region with no non-artwork text masks those cells until nowMs + wholeEvery.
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
        assertEquals(40, session.seenGrid(gridNow, gridBefore, wholeDue = false, nowMs = 12_000L)[0])
        assertEquals(180, session.seenGrid(gridNow, gridBefore, wholeDue = false, nowMs = 15_000L)[0])
        session.clearArtMask()
        assertEquals(180, session.seenGrid(gridNow, gridBefore, wholeDue = false, nowMs = 6_000L)[0])

        assertTrue(GameSceneSession.otherWords("Dr.ロマン", "雷夫"))
        assertFalse(GameSceneSession.otherWords("サポーター", "あサポータ"))

        val activeFrame = frameOf(800, 600) { x, y ->
            if ((x % 6) < 2 && (y % 6) < 2) grey(20) else grey(245)
        }
        val buttonKana = GameLine("スキル", box(100, 200, 200, 232), backdropError = 2.0, typeHeight = 28)
        val buttonKanji = GameLine("成長", box(105, 236, 195, 268), backdropError = 2.0, typeHeight = 28)
        val translucentLabel = GameLine("レベルアップ", box(320, 200, 500, 234), backdropError = 22.0, typeHeight = 30)
        val lines = listOf(buttonKana, buttonKanji, translucentLabel)

        // Before "レベルアップ" is known to StableLines, translucentLabel (ON_ARTWORK, backdropError = 22) is excluded.
        assertTrue(session.selectShown(activeFrame, lines, emptyList(), emptySet()).first.isEmpty())

        // Settle "レベルアップ" once on a plain panel so lines.knows("レベルアップ") becomes true.
        val plainLabel = translucentLabel.copy(backdropError = 2.0)
        val settled = session.settle(
            pixels = activeFrame,
            read = listOf(plainLabel),
            shown = listOf(plainLabel),
            dialogue = emptySet(),
            speakers = emptySet(),
            sceneChanged = false,
            typingNowMs = 1_000L,
            settleNowMs = 1_000L,
            stillOnScreen = { true },
        )
        assertEquals(1, settled.update.settled.size)

        // Now selectShown rescues translucentLabel while still excluding stacked buttonKana + buttonKanji.
        val (labels, shown) = session.selectShown(activeFrame, lines, emptyList(), emptySet())
        assertEquals(setOf(translucentLabel), labels)
        assertEquals(listOf(translucentLabel), shown)
    }

    @Test
    fun `typewriter room holds typing dialogue and hiragana fragments caps typedLately at 4s and lets speakers settle`() {
        val midPiece = GameLine("自分が連邦生徒会の顔だという", box(360, 520, 760, 556), backdropError = 2.0, typeHeight = 30)
        assertEquals(
            box(180, 520, 910, 600),
            GameSceneSession.typingRoomOf(midPiece, boxLeft = 180, frameWidth = 1000, frameHeight = 600),
        )
        val hiraganaPiece = GameLine("活を送", box(200, 520, 310, 556), backdropError = 2.0, typeHeight = 30)
        assertEquals(
            box(310, 520, 370, 556),
            GameSceneSession.typingAfterOf(hiraganaPiece, frameWidth = 1000),
        )

        val session = GameSceneSession()
        val panel = frameOf(1000, 600) { x, y ->
            if (x in 180..760 && y in 460..555 && (x % 4) < 2) grey(30) else grey(240)
        }
        val speaker = GameLine("リン", box(180, 460, 260, 494), backdropError = 2.0, typeHeight = 30)
        val typingDialogue = GameLine("連邦生徒会統括室の室長および、", box(180, 520, 640, 556), backdropError = 2.0, typeHeight = 30)
        val dialogueSet = setOf(speaker, typingDialogue)
        val speakerSet = setOf(speaker)
        val expectedRoom = GameSceneSession.typingRoomOf(typingDialogue, boxLeft = 180, frameWidth = 1000, frameHeight = 600)

        // Frame 1 (t = 1_000 ms) & Frame 2 (t = 1_500 ms): room is still typing -> speaker settles on frame 2, dialogue is held back, typedLately = true.
        session.settle(
            panel, listOf(speaker, typingDialogue), listOf(speaker, typingDialogue), dialogueSet, speakerSet,
            sceneChanged = false, typingNowMs = 1_000L, settleNowMs = 1_000L,
            stillInPieces = { b, _ -> b != expectedRoom },
        )
        assertTrue(session.typedLately)

        val second = session.settle(
            panel, listOf(speaker, typingDialogue), listOf(speaker, typingDialogue), dialogueSet, speakerSet,
            sceneChanged = false, typingNowMs = 1_500L, settleNowMs = 1_500L,
            stillInPieces = { b, _ -> b != expectedRoom },
        )
        assertEquals(listOf(speaker), second.update.settled.map { it.line })
        assertTrue(session.typedLately)

        // Still held at 4_999 ms (3_999 ms elapsed < 4_000 ms), then at 5_000 ms typedLately turns false and StableLines releases it.
        val at4999 = session.settle(
            panel, listOf(speaker, typingDialogue), listOf(speaker, typingDialogue), dialogueSet, speakerSet,
            sceneChanged = false, typingNowMs = 4_999L, settleNowMs = 4_999L,
            stillInPieces = { b, _ -> b != expectedRoom },
        )
        assertTrue(at4999.update.settled.isEmpty())
        assertTrue(session.typedLately)

        val at5000 = session.settle(
            panel, listOf(speaker, typingDialogue), listOf(speaker, typingDialogue), dialogueSet, speakerSet,
            sceneChanged = false, typingNowMs = 5_000L, settleNowMs = 5_000L,
            stillInPieces = { b, _ -> b != expectedRoom },
        )
        assertEquals(listOf(typingDialogue), at5000.update.settled.map { it.line })
        assertFalse(session.typedLately)

        // Once typing stops (stillInPieces = true), typingSince resets to 0L so the next typing burst starts a fresh 4s window.
        session.settle(
            panel, listOf(speaker, typingDialogue), listOf(speaker, typingDialogue), dialogueSet, speakerSet,
            sceneChanged = false, typingNowMs = 5_400L, settleNowMs = 5_400L,
            stillInPieces = { _, _ -> true },
        )
        assertFalse(session.typedLately)

        // Non-dialogue hiragana phrase ("活を送") is held back by typingAfter, while katakana menu label ("ステータス") settles across 2 frames.
        val menuLabel = GameLine("ステータス", box(200, 100, 360, 136), backdropError = 2.0, typeHeight = 30)
        val afterBox = GameSceneSession.typingAfterOf(hiraganaPiece, frameWidth = 1000)
        session.settle(
            panel, listOf(hiraganaPiece, menuLabel), listOf(hiraganaPiece, menuLabel), emptySet(), emptySet(),
            sceneChanged = false, typingNowMs = 6_000L, settleNowMs = 6_000L,
            stillInPieces = { b, _ -> b != afterBox },
        )
        val nonDialogueSecond = session.settle(
            panel, listOf(hiraganaPiece, menuLabel), listOf(hiraganaPiece, menuLabel), emptySet(), emptySet(),
            sceneChanged = false, typingNowMs = 6_500L, settleNowMs = 6_500L,
            stillInPieces = { b, _ -> b != afterBox },
        )
        assertEquals(listOf(menuLabel), nonDialogueSecond.update.settled.map { it.line })
        assertTrue(session.typedLately)
    }

    @Test
    fun `withdrawReplaced shifts scrolled overlays removes replaced ones holds unchanged misses and repaints shaded panels`() {
        val session = GameSceneSession()
        val styleMemory = GameStyleMemory()
        val window = box(0, 0, 400, 320)
        val baseBox = box(60, 120, 260, 160)

        fun chatFrame(shiftY: Int = 0, panelLevel: Int = 242): ArrayFramePixels = frameOf(400, 320) { x, y ->
            val ry = y - shiftY
            // Asymmetric stroke pattern across columns so vertical shift matches uniquely and replacement differs strongly.
            val inked = ry in 128..150 && x in 68..248 && ((x < 140 && (x % 5) < 3) || (x >= 165 && (x % 7) < 2))
            if (inked) grey(25) else grey(panelLevel)
        }

        val frame0 = chatFrame()
        val line0 = GameLine("ゆっくり休んでちょうだい。", baseBox, backdropError = 2.0, typeHeight = 30)
        val dlg = setOf(line0)
        val s1 = session.settle(
            frame0, listOf(line0), listOf(line0), dlg, emptySet(),
            sceneChanged = false, typingNowMs = 1_000L, settleNowMs = 1_000L, stillOnScreen = { true },
        )
        val b1 = session.buildElements(frame0, listOf(line0), listOf(line0), dlg, emptySet(), s1.update, window, "pkg.game", styleMemory, emptyList())
        assertEquals(1, b1.weighed.size)
        val published = b1.weighed.single()
        assertNotNull(published.style.backdrop)
        assertEquals(0L, published.revision.value)

        // Unchanged frame produces neither moved nor removed in withdrawReplaced, and no repaint in buildElements.
        assertEquals(GameSceneSession.Withdrawal(emptyList(), emptyList()), session.withdrawReplaced(frame0))
        val sSame = session.settle(frame0, listOf(line0), listOf(line0), dlg, emptySet(), false, 1_400L, 1_400L)
        val bSame = session.buildElements(frame0, listOf(line0), listOf(line0), dlg, emptySet(), sSame.update, window, "pkg.game", styleMemory, emptyList())
        assertTrue(bSame.repainted.isEmpty())

        // Panel shade change (242 -> 185) under a still-read line triggers repainted with the same element id.
        val shadedFrame = chatFrame(panelLevel = 185)
        val sShade = session.settle(shadedFrame, listOf(line0), listOf(line0), dlg, emptySet(), false, 1_800L, 1_800L)
        assertTrue(sShade.update.settled.isEmpty())
        val bShade = session.buildElements(shadedFrame, listOf(line0), listOf(line0), dlg, emptySet(), sShade.update, window, "pkg.game", styleMemory, emptyList())
        assertEquals(listOf(published.id), bShade.repainted.map { it.id })

        // Slow vertical scroll by +20 px shifts the published overlay in withdrawReplaced without removing it.
        val scrolledFrame = chatFrame(shiftY = 20, panelLevel = 185)
        val scrolledOut = session.withdrawReplaced(scrolledFrame)
        assertTrue(scrolledOut.removed.isEmpty())
        assertEquals(1, scrolledOut.moved.size)
        assertEquals(published.id, scrolledOut.moved.single().id)
        assertEquals(published.bounds.top + 20, scrolledOut.moved.single().bounds.top)

        // OCR misses for 5 frames while pixels at the shifted place stay unchanged: heldStill prevents withdrawal.
        repeat(5) { step ->
            val missed = session.settle(scrolledFrame, emptyList(), emptyList(), emptySet(), emptySet(), false, 2_200L + step * 300L, 2_200L + step * 300L)
            assertTrue(missed.removedIds.isEmpty())
        }

        // Blank panel (no ink) withdraws the line immediately in settle with Why.BLANK.
        val blankFrame = frameOf(400, 320) { _, _ -> grey(185) }
        val blankOut = session.settle(blankFrame, emptyList(), emptyList(), emptySet(), emptySet(), false, 4_000L, 4_000L)
        assertEquals(listOf(published.id), blankOut.removedIds)
        assertTrue(StableLines.Why.BLANK in blankOut.update.why.values)

        // Re-publish on frame0, then replace the box with an unrelated heavy ink block that matches at no shift -> withdrawReplaced removes it.
        val sRe = session.settle(frame0, listOf(line0), listOf(line0), dlg, emptySet(), false, 5_000L, 5_000L, stillOnScreen = { true })
        val reElem = session.buildElements(frame0, listOf(line0), listOf(line0), dlg, emptySet(), sRe.update, window, "pkg.game", styleMemory, emptyList()).weighed.single()
        val replacedFrame = frameOf(400, 320) { x, y ->
            if (x in 60..160 && y in 120..160) grey(15) else grey(242)
        }
        val replacedOut = session.withdrawReplaced(replacedFrame)
        assertTrue(replacedOut.moved.isEmpty())
        assertEquals(listOf(reElem.id), replacedOut.removed)
    }

    @Test
    fun `clear resets pre-lock and lock-protected session state and bumps session revision`() {
        val session = GameSceneSession()
        val styleMemory = GameStyleMemory()
        val window = box(0, 0, 1280, 720)
        val dialogueBox = box(200, 520, 680, 560)
        val panel = frameOf(1280, 720) { x, y ->
            if (x in 208..660 && y in 528..550 && (x % 4) < 2) grey(25) else grey(240)
        }

        // 1. Establish speaker + sentence conversation place, look cache, script/kana votes, and art mask.
        val speaker = GameLine("リン", box(200, 465, 290, 505), backdropError = 2.0, typeHeight = 34)
        val sentence = GameLine("こんにちは、先生。今日も頑張りましょう。", dialogueBox, backdropError = 2.0, typeHeight = 34)
        val raw1 = listOf(speaker, sentence)
        session.keepUnchanged(panel, emptyList(), listOf(sentence))
        val sel1 = session.updateScriptAndSelect(raw1, 720, 1280)
        session.resolveDialogue(panel, raw1, sel1, sceneChanged = false, now = 5_000L)

        // Verify BEFORE clear(): a 4-letter unpunctuated reply at dialogueBox IS classified as dialogue via remembered conversation place.
        val shortReply = GameLine("もちろん", box(200, 522, 350, 558), backdropError = 2.0, typeHeight = 34)
        val selBefore = session.updateScriptAndSelect(listOf(shortReply), 720, 1280)
        assertTrue(shortReply in session.resolveDialogue(panel, listOf(shortReply), selBefore, sceneChanged = false, now = 5_500L).dialogue)

        // 2. Establish a 3-bubble left-aligned chat column and verify BEFORE clear() that alignToChatColumn snaps tailedBubble.
        val chatRaw = listOf(
            GameLine("こんにちは、先生！", box(260, 140, 560, 180), backdropError = 2.0, typeHeight = 32),
            GameLine("今日はいい天気ですね。", box(260, 240, 620, 280), backdropError = 2.0, typeHeight = 32),
            GameLine("よろしくお願いします。", box(260, 340, 600, 380), backdropError = 2.0, typeHeight = 32),
        )
        val chatSel = session.updateScriptAndSelect(chatRaw, 720, 1280)
        session.resolveDialogue(panel, chatRaw, chatSel, sceneChanged = false, now = 5_600L)
        val tailedBubble = GameLine("んー", box(244, 440, 320, 480), backdropError = 2.0, typeHeight = 32)
        assertEquals(260 - GameSceneSession.COLUMN_START_SLACK_PX, session.alignToChatColumn(tailedBubble, speaker = false).bounds.left)

        // 3. Establish art mask, typedLately = true, and a published erased overlay; verify each BEFORE clear().
        val gBefore = IntArray(GRID_COLUMNS * GRID_ROWS) { 30 }
        val gNow = IntArray(GRID_COLUMNS * GRID_ROWS) { 160 }
        session.updateArtMask(
            read = emptyList(),
            linesBefore = emptyList(),
            lastGridBefore = gBefore,
            grid = gNow,
            readParts = listOf(intArrayOf(0, 0, 100, 80)),
            how = "1 parts, 2%",
            frameWidth = 1280,
            frameHeight = 720,
            nowMs = 5_000L,
            wholeEvery = 10_000L,
        )
        assertEquals(30, session.seenGrid(gNow, gBefore, wholeDue = false, nowMs = 6_000L)[0])

        val settledSentence = session.settle(
            panel, listOf(sentence), listOf(sentence), setOf(sentence), emptySet(),
            sceneChanged = false, typingNowMs = 5_700L, settleNowMs = 5_700L, stillOnScreen = { true },
        )
        val built = session.buildElements(panel, listOf(sentence), listOf(sentence), setOf(sentence), emptySet(), settledSentence.update, window, "pkg.game", styleMemory, emptyList())
        assertEquals(1, built.weighed.size)

        val typingFragment = GameLine("活を送", box(200, 600, 310, 634), backdropError = 2.0, typeHeight = 30)
        session.settle(
            panel, listOf(typingFragment), listOf(typingFragment), emptySet(), emptySet(),
            sceneChanged = false, typingNowMs = 5_800L, settleNowMs = 5_800L, stillInPieces = { _, _ -> false },
        )
        assertTrue(session.typedLately)
        assertEquals(true, session.otherScript)
        assertTrue(session.kanaVotes > 0.0)
        assertEquals(0L, session.session)

        // Act: reset everything in GameSceneSession.
        session.clear()

        // Assert every pre-lock and lock-protected state item returned to initial state (and session incremented to 1).
        assertEquals(1L, session.session)
        assertFalse(session.typedLately)
        assertNull(session.otherScript)
        assertEquals(0.0, session.latinVotes)
        assertEquals(0.0, session.kanaVotes)
        assertEquals(0.0, session.otherVotes)
        assertEquals(160, session.seenGrid(gNow, gBefore, wholeDue = false, nowMs = 6_000L)[0])

        // Conversation place cleared: the exact same shortReply that was dialogue before clear() is no longer dialogue.
        val selAfter = session.updateScriptAndSelect(listOf(shortReply), 720, 1280)
        assertFalse(shortReply in session.resolveDialogue(panel, listOf(shortReply), selAfter, sceneChanged = false, now = 6_000L).dialogue)

        // Chat columns cleared: alignToChatColumn leaves tailedBubble's left edge at 244 instead of snapping to 258.
        assertEquals(244, session.alignToChatColumn(tailedBubble, speaker = false).bounds.left)

        // lastLooks cleared: noisy/fresh reading at sentence's old box is taken instead of keeping old sentence.
        val freshAtSamePlace = sentence.copy(text = "新しいセリフです。")
        assertEquals(listOf(freshAtSamePlace), session.keepUnchanged(panel, listOf(sentence), listOf(freshAtSamePlace)))

        // Published/erased tracking cleared: replacing the frame at dialogueBox produces no withdrawal.
        val replacedPanel = frameOf(1280, 720) { x, y ->
            if (x in 200..380 && y in 520..560) grey(15) else grey(240)
        }
        assertEquals(GameSceneSession.Withdrawal(emptyList(), emptyList()), session.withdrawReplaced(replacedPanel))
    }
}
