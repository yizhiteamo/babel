package com.babel.domain.game

import com.babel.core.model.TextBounds
import com.babel.core.model.TextElement
import com.babel.core.model.TextElementId
import com.babel.domain.game.GameFrameLook.ACTIVE_CONTRAST
import com.babel.domain.game.GameFrameLook.GRID_COLUMNS
import com.babel.domain.game.GameFrameLook.GRID_ROWS
import com.babel.domain.game.GameFrameLook.STILL_LOOK_LUMA
import com.babel.domain.game.GameFrameLook.contrastOf
import com.babel.domain.game.GameFrameLook.covers
import com.babel.domain.game.GameFrameLook.dimmed
import com.babel.domain.game.GameFrameLook.foundAt
import com.babel.domain.game.GameFrameLook.inked
import com.babel.domain.game.GameFrameLook.largestDifference
import com.babel.domain.game.GameFrameLook.lookDifference
import com.babel.domain.game.GameFrameLook.replaced
import com.babel.domain.game.GameFrameLook.replacedSince
import com.babel.domain.game.GameFrameLook.sharedShift
import com.babel.domain.game.GameLineRefiner.Companion.overlaps
import com.babel.domain.game.GameLineStyle.sameRow
import com.babel.domain.game.GamePanelSampler.REGION_GAP_CELLS
import com.babel.domain.game.GamePanelSampler.panelAround
import com.babel.domain.game.GamePanelSampler.panelsOf
import com.babel.domain.game.GamePanelSampler.repainted
import com.babel.domain.game.GameStyleMemory.Companion.SAME_TYPE_RATIO
import com.babel.domain.vision.JapaneseScript
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Per-game scene, script-vote, dynamic art-mask, dialogue-memory,
 * typewriter-room, and overlay-withdrawal session state for `GameTextSource`.
 *
 * **Not thread-safe.** Its state and methods fall into two groups with distinct
 * calling contexts:
 *
 * 1. **Pre-lock analysis state** (`otherScript`, `latinVotes`, [kanaVotes],
 *    `otherVotes`, `lastSelected`, `speakerSpots`, `conversation`,
 *    `chatColumns`, `senders`, `lastLooks`, `artUntil`): mutated by
 *    [seenGrid], [clearArtMask], [keepUnchanged], [updateScriptAndSelect],
 *    [updateArtMask], [resolveDialogue], and [selectShown], which **must only
 *    be called sequentially on the single `readOne` consumer coroutine** before
 *    acquiring `GameTextSource.lock` (so ML Kit OCR never blocks
 *    [withdrawReplaced]). [kanaVotes] and `chatColumns` ([alignToChatColumn])
 *    are also read later in the same `readOne` turn inside `GameTextSource.lock`,
 *    and [selectShown] reads `lines.knows`.
 * 2. **Lock-protected settling, publication, and withdrawal state** (`lines`,
 *    [session], `published`, `shownElements`, `erased`, `publishedLooks`,
 *    `typingSince`, [typedLately]): mutated and read by [settle],
 *    [buildElements], [withdrawReplaced], and [clear], which **must only be
 *    called while holding `GameTextSource.lock`** ([typedLately] is also read
 *    at the start of `readOne` on the single consumer coroutine).
 *
 * Leading-icon bounds (`iconBoxes`) are owned by `GameTextSource`'s fixed
 * [GameLineRefiner] instance and cleared per recognised region in
 * [GameLineRefiner.clearIconsIn] at the start of `recognise` (not in [clear]).
 */
class GameSceneSession {

    data class DialogueResolution(
        val kept: List<GameLine>,
        val dialogue: Set<GameLine>,
        val speakers: Set<GameLine>,
    )

    data class SettleBatch(
        val update: StableLines.Update,
        val removedIds: List<TextElementId>,
    )

    data class ElementBatch(
        val repainted: List<TextElement>,
        val settled: List<Pair<StableLines.Settled, TextElement>>,
        val weighed: List<TextElement>,
    )

    data class Withdrawal(
        val moved: List<TextElement>,
        val removed: List<TextElementId>,
    )

    private var lines = StableLines()

    var otherScript: Boolean? = null
        private set
    var latinVotes = 0.0
        private set

    /**
     * Kana seen lately: a game written in Japanese. Its kanji-only names —
     * 「風紀委員会」 — are then Japanese too, and are translated rather than
     * taken for Chinese already in the reader's language.
     */
    var kanaVotes = 0.0
        private set
    var otherVotes = 0.0
        private set
    private var lastSelected: List<GameLine> = emptyList()

    /** A chat's senders seen lately; see [GameLayout.repeatedNames]. */
    private val senders = LinkedHashSet<String>()

    /** A chat's columns seen lately, and when; see [GameLayout.ChatColumn]. */
    private val chatColumns = mutableListOf<Pair<GameLayout.ChatColumn, Long>>()

    /** Where a conversation has been lately, and when; see [GameLayout.conversationPlaces]. */
    private val conversation = mutableListOf<Pair<TextBounds, Long>>()
    private var speakerSpots: List<TextBounds> = emptyList()

    /**
     * Bumped when the screen is cleared. A conversation's lines share one, so
     * the translator's dialogue context carries across them (`PageContext`
     * pages by revision).
     */
    var session = 0L
        private set
    private val published = mutableMapOf<String, TextElementId>()

    /** What each published key was last shown as, for moving it; see [withdrawReplaced]. */
    private val shownElements = mutableMapOf<String, TextElement>()

    /**
     * A published line whose original was painted out, and the panel it was
     * painted from, for [repainted].
     */
    private class Erased(val line: GameLine, val conversational: Boolean, val speaker: Boolean, val panel: Pair<Double, Double>)
    private val erased = mutableMapOf<String, Erased>()

    /** Where each published line was and what its place looked like then, for [replacedSince]. */
    private val publishedLooks = mutableMapOf<String, Pair<TextBounds, IntArray>>()

    /** What each line of `lastLines` looked like, for [keepUnchanged]. */
    private var lastLooks: Map<GameLine, IntArray> = emptyMap()

    /** Grid cells of moving art, until when; see `readOne`. */
    private val artUntil = LongArray(GRID_COLUMNS * GRID_ROWS)

    /** A line of dialogue was typing out on the last picture read; see `readOne`. */
    var typedLately = false
        private set
    private var typingSince = 0L

    fun seenGrid(grid: IntArray, lastGrid: IntArray?, wholeDue: Boolean, nowMs: Long): IntArray =
        if (wholeDue) grid else lastGrid?.let { before -> IntArray(grid.size) { if (artUntil[it] > nowMs) before[it] else grid[it] } } ?: grid

    fun clearArtMask() {
        artUntil.fill(0L)
    }

    /**
     * A line whose pixels have not changed keeps its last reading. Over
     * moving art the recogniser reads the same still line differently from
     * frame to frame, and behind a translucent history screen it took in the
     * dimmed dialogue box or did not — six readings of one entry, each
     * withdrawing the last. Where the line's own pixels are the same as they
     * were, so is its text; only a line whose pixels changed — typed, scrolled,
     * replaced — is read again.
     */
    fun keepUnchanged(pixels: FramePixels, lastLines: List<GameLine>, fresh: List<GameLine>): List<GameLine> {
        val looks = HashMap<GameLine, IntArray>()
        val still = lastLines.filter { old ->
            val before = lastLooks[old] ?: return@filter false
            val now = GameFrameLook.lookOf(pixels, old.bounds) ?: return@filter false
            looks[old] = now
            largestDifference(before, now) <= STILL_LOOK_LUMA
        }
        // A fresh reading that reaches past the still line — a typewriter's
        // next characters, outside the box the line had — is a changed line.
        fun within(inner: TextBounds, outer: TextBounds): Boolean {
            val slack = outer.height / 2
            return inner.left >= outer.left - slack && inner.right <= outer.right + slack &&
                inner.top >= outer.top - slack && inner.bottom <= outer.bottom + slack
        }
        val grown = still.filter { old -> fresh.any { covers(old.bounds, it.bounds) && !within(it.bounds, old.bounds) } }.toSet()
        // Or read now as pieces where it was one line: a speaker's row read
        // before its dialogue had typed was not split into name and
        // affiliation, and, its pixels unchanged, stayed one label —
        // 「阿子风纪委员会」 — for the whole line.
        val split = still.filter { old -> fresh.count { within(it.bounds, old.bounds) && it.text != old.text } >= 2 }.toSet()
        val stillKept = still - grown - split
        val kept = fresh.filter { line -> stillKept.none { covers(it.bounds, line.bounds) } } + stillKept
        for (line in kept) if (line !in looks) GameFrameLook.lookOf(pixels, line.bounds)?.let { looks[line] = it }
        lastLooks = looks
        return kept
    }

    fun updateScriptAndSelect(read: List<GameLine>, frameHeight: Int, frameWidth: Int): List<GameLine> {
        // Speaker labels kept with their dialogue, wrapped lines joined into
        // one utterance (`GameLayout`).
        // Which script the game is written in, remembered for the frames that
        // show too little text to tell (`GameLayout.controls`).
        // Which script the game is written in, voted over recent frames so one
        // frame of a shout in Latin letters does not change it.
        val (latin, other) = GameLayout.scriptLetters(read)
        kanaVotes = kanaVotes * SCRIPT_VOTE_DECAY + read.sumOf { line -> line.text.count { JapaneseScript.isPresentIn(it.toString()) } }
        latinVotes = latinVotes * SCRIPT_VOTE_DECAY + latin
        otherVotes = otherVotes * SCRIPT_VOTE_DECAY + other
        if (latinVotes + otherVotes >= GameLayout.MIN_SCRIPT_LETTERS) otherScript = latinVotes * 2 < latinVotes + otherVotes
        val selected = GameLayout.select(
            read, frameHeight, frameWidth, otherScript, before = lastSelected, speakerSpots = speakerSpots,
            columns = chatColumns.map { it.first },
        )
        lastSelected = selected
        return selected
    }

    fun updateArtMask(
        read: List<GameLine>,
        linesBefore: List<GameLine>,
        lastGridBefore: IntArray?,
        grid: IntArray,
        readParts: List<IntArray>,
        how: String,
        frameWidth: Int,
        frameHeight: Int,
        nowMs: Long,
        wholeEvery: Long,
    ) {
        // Art is what changed and said nothing new: every line read there now
        // was read there before. A line still typing, a scrolled bubble, a
        // new choice — new words — keeps its part read. A whole reading is
        // how anything new over art is found.
        val cw = frameWidth.toFloat() / GRID_COLUMNS
        val ch = frameHeight.toFloat() / GRID_ROWS
        val parts = readParts.ifEmpty {
            if (how != "whole") emptyList() else ChangedBand.regions(lastGridBefore, grid, GRID_COLUMNS, gap = REGION_GAP_CELLS).map { region ->
                intArrayOf((region.columns.first * cw).toInt(), (region.rows.first * ch).toInt(), ((region.columns.last + 1) * cw).toInt(), ((region.rows.last + 1) * ch).toInt())
            }
        }
        for (part in parts) {
            val inPart = read.filter { it.bounds.right > part[0] && it.bounds.left < part[2] && it.bounds.bottom > part[1] && it.bounds.top < part[3] }
            // The same words in the same place: scrolled, a chat's bubbles say
            // what they said, somewhere else, and are not art. Nor are words
            // read off the art itself, or a label over it read a little
            // differently: a student's waterfall and the translucent panel
            // over it were never left alone, and were read whole 20 times a
            // minute on a screen nobody touched.
            val minSide = minOf(frameHeight, frameWidth)
            if (inPart.any { line ->
                    GameTextFilter.judge(line, minSide) != GameTextFilter.Verdict.ON_ARTWORK &&
                        linesBefore.none { !otherWords(it.text, line.text) && abs(it.bounds.top - line.bounds.top) <= line.bounds.height / 2 && abs(it.bounds.left - line.bounds.left) <= line.bounds.height }
                }
            ) continue
            for (r in (part[1] / ch).toInt() until ((part[3] / ch).toInt() + 1).coerceAtMost(GRID_ROWS))
                for (c in (part[0] / cw).toInt() until ((part[2] / cw).toInt() + 1).coerceAtMost(GRID_COLUMNS))
                    artUntil[r * GRID_COLUMNS + c] = nowMs + wholeEvery
        }
    }

    fun resolveDialogue(
        pixels: FramePixels,
        read: List<GameLine>,
        selected: List<GameLine>,
        sceneChanged: Boolean,
        now: Long,
        inspect: ((read: List<GameLine>, kept: List<GameLine>, dialogue: Set<GameLine>, speakers: Set<GameLine>, why: Map<GameLine, String>) -> Unit)? = null,
    ): DialogueResolution {
        for (spot in GameLayout.speakerSpots(selected, minOf(pixels.height, pixels.width))) {
            val others = speakerSpots.filter { abs(it.left - spot.left) > spot.height / 2 || abs(it.top - spot.top) > spot.height / 2 }
            speakerSpots = (listOf(spot) + others).take(MAX_SPEAKER_SPOTS)
        }
        // Everything remembered of where dialogue stood goes with the scene:
        // a skill's pop-up — its name over its description, a speaker over a
        // line — left its place remembered after it closed, and for a minute
        // the status screen's labels under it were translated as dialogue,
        // then vanished.
        if (sceneChanged) {
            chatColumns.clear()
            conversation.clear()
            senders.clear()
        }
        for (place in GameLayout.conversationPlaces(selected)) {
            conversation.removeAll { (old, _) -> covers(old, place) }
            conversation += place to now
        }
        // A speaker the story keeps hidden — 「？？？」 — is a name too, though
        // it has no letters and is left out as a figure: the line under it
        // is said. 「……待て。」 under it was too short to be a sentence, and
        // with the scene cut every few lines the box was never remembered.
        for (name in read.filter { r -> r.text.trim().length in 2..4 && r.text.trim().all { it in "?？" } }) {
            for (said in selected.filter { GameLayout.speaksAbove(name.bounds, it.bounds) && it.text.any(Char::isLetter) }) {
                conversation.removeAll { (old, _) -> covers(old, said.bounds) }
                conversation += said.bounds to now
            }
        }
        conversation.removeAll { (_, at) -> now - at > CONVERSATION_KEPT_MS }
        while (conversation.size > MAX_CONVERSATION_PLACES) conversation.removeAt(0)
        val places = conversation.map { it.first }
        // A chat's columns: gone with the scene — closed, the chat's place
        // is the home screen's buttons — and otherwise kept a while, so a
        // screen of short replies scrolled into view is still the chat.
        chatColumns.removeAll { (_, at) -> now - at > CONVERSATION_KEPT_MS }
        val columns = chatColumns.map { it.first }
        senders += GameLayout.repeatedNames(selected)
        while (senders.size > MAX_SENDERS) senders.remove(senders.first())
        val panels = panelsOf(pixels)
        val kept = GameLayout.joinWrapped(
            GameLayout.joinRows(selected, GameLayout.dialogue(selected, places, columns, senders, panels)),
            panels,
        )

        val dialogue = GameLayout.dialogue(kept, places, columns, senders, panels)
        val speakers = GameLayout.speakers(kept, places, columns, senders, panels)
        inspect?.let { look ->
            val reasons = HashMap<GameLine, String>()
            GameLayout.dialogue(kept, places, columns, senders, panels, reasons)
            look(read, kept, dialogue, speakers, reasons)
        }
        for (column in GameLayout.chatColumns(dialogue - speakers, GameLayout.underRepeatedNames(kept))) {
            val i = chatColumns.indexOfFirst { it.first.sameAs(column) }
            if (i < 0) chatColumns += column to now else chatColumns[i] = chatColumns[i].first.merged(column) to now
        }
        return DialogueResolution(kept, dialogue, speakers)
    }

    fun selectShown(
        pixels: FramePixels,
        read: List<GameLine>,
        kept: List<GameLine>,
        dialogue: Set<GameLine>,
        unchangedSince: (TextBounds) -> Boolean = { true },
    ): Pair<Set<GameLine>, List<GameLine>> {
        // Only what reads as dialogue: a line someone speaks, a narration, a
        // choice, an instruction or a pop-up's sentence — and the speaker's
        // name over it. A game's interface is left as it is. Measured on Blue
        // Archive's mission menu and Fate/Grand Order's battles: its labels
        // are short words, most of them kanji a Chinese reader reads anyway,
        // drawn on art the patch cannot paint back cleanly; translated, they
        // came out half-covered (「合同火力演習」 as 「大决战」 and 「演习」 over
        // what was left of it), came and went as the art moved, and stood
        // between the player and the buttons — for words learnt in an hour.
        // And the interface words the reader cannot read, where they can be
        // painted out cleanly and are not behind something: on a plain panel,
        // in full contrast — a pop-up dims what is behind it, and the labels
        // there are not what the player is looking at
        // (`docs/systems/game-text.md`).
        val minSide = minOf(pixels.height, pixels.width)
        // Labels of one row of one size: a skill card's four labels. A row of
        // three translated beside one over the selected card's glow (backdrop
        // 16–17) left 「EXスキル」 alone in Japanese now and then.
        fun rowMates(line: GameLine) = read.filter { o ->
            o !== line && sameRow(o.bounds, line.bounds) && GameLayout.unreadableLabel(o) &&
                min(o.typeHeight, line.typeHeight).toDouble() / max(o.typeHeight, line.typeHeight) >= SAME_TYPE_RATIO
        }
        // A button of two stacked words, one of them kanji: 「スキル」 over 「成長」.
        // Only the kana half was a label to translate, and 「技能」 stood alone
        // in the corner of a slanted button over the untranslated 「成長」. Such
        // a button is the game's, like 「固有武器」 beside it: left whole.
        fun halfOfButton(line: GameLine) = read.any { o ->
            val stacked = (o.bounds.top - line.bounds.bottom) in -line.typeHeight / 4..line.typeHeight * 2 / 3 ||
                (line.bounds.top - o.bounds.bottom) in -line.typeHeight / 4..line.typeHeight * 2 / 3
            val centred = abs((o.bounds.left + o.bounds.right) / 2 - (line.bounds.left + line.bounds.right) / 2) <= line.typeHeight
            o !== line && stacked && centred && o.text.none(Char::isDigit) &&
                o.text.filter(Char::isLetter).let { l -> l.length >= 2 && l.all { it in '一'..'鿿' } } &&
                min(o.typeHeight, line.typeHeight).toDouble() / max(o.typeHeight, line.typeHeight) >= SAME_TYPE_RATIO
        }
        val labels = read.filter { line ->
            kept.none { it.bounds == line.bounds && it in dialogue } && GameLayout.unreadableLabel(line) && !halfOfButton(line) &&
                GameTextFilter.judge(line, minOf(pixels.height, pixels.width)).let {
                    it == GameTextFilter.Verdict.TRANSLATE || it == GameTextFilter.Verdict.TOO_SMALL ||
                        // A label already translated on a plain panel is
                        // translated on a translucent one too: 「レベルアップ」 on
                        // one student's page and not on the next, its tab over
                        // her blurred art (backdrop 17–24), read as two kinds of
                        // screen. How busy a backdrop is still a panel (28)
                        // is a first guess from these tabs, not a measurement.
                        (
                            it == GameTextFilter.Verdict.ON_ARTWORK && line.backdropError <= KNOWN_LABEL_MAX_BACKDROP &&
                                (lines.knows(line.text) || rowMates(line).count { m -> GameTextFilter.judge(m, minSide) == GameTextFilter.Verdict.TRANSLATE } >= 2)
                            )
                } &&
                contrastOf(pixels, line.bounds) >= ACTIVE_CONTRAST
        }.toSet()
        // Nothing behind a dimmer, dialogue or label: a pop-up darkens the
        // screen under it, and the student's name and role there were read
        // as a sentence and a reply and drawn over the dark — at the pop-up's
        // side, the player not looking at them. Dimmed, nothing in the line
        // is bright: neither its ink nor its panel.
        val shown = (kept.filter { it in dialogue } + labels.filter { l -> kept.none { it.bounds == l.bounds && it in dialogue } })
            .filter { unchangedSince(it.bounds) && !dimmed(pixels, it.bounds) }
        return labels to shown
    }

    /**
     * Aligns a left-aligned chat message's start to its remembered column edge.
     * Must only be called inside `GameTextSource.lock`.
     */
    fun alignToChatColumn(read0: GameLine, speaker: Boolean): GameLine {
        // A message in a chat's column starts at the column, not where
        // the recogniser's box did: 「んー」's box began on its bubble's
        // tail, and its translation was set out past the bubble.
        val column = if (speaker) null else chatColumns.firstOrNull { (c, _) -> !c.rightAligned && c.holds(read0) }?.first
        return if (column != null && read0.bounds.left < column.edge - read0.typeHeight / 4) {
            read0.copy(bounds = TextBounds(column.edge - COLUMN_START_SLACK_PX, read0.bounds.top, read0.bounds.right, read0.bounds.bottom, read0.bounds.space))
        } else {
            read0
        }
    }

    /**
     * Advances [StableLines] and typewriter-room tracking, removing gone lines
     * from the published/erased maps. Must only be called inside `GameTextSource.lock`.
     */
    fun settle(
        pixels: FramePixels,
        read: List<GameLine>,
        shown: List<GameLine>,
        dialogue: Set<GameLine>,
        speakers: Set<GameLine>,
        sceneChanged: Boolean,
        typingNowMs: Long,
        settleNowMs: Long,
        stillOnScreen: (GameLine) -> Boolean = { false },
        stillInPieces: (TextBounds, Int) -> Boolean? = { _, _ -> null },
    ): SettleBatch {
        // A line of dialogue is still only if the rest of its box is: a
        // typewriter line's typed part stands still while the letters
        // after it, and the next row, are still appearing. Taken as still
        // by its own box, 「連邦生徒会統括室の室長および、」 was published
        // half typed, and its translation stood over the line as the rest
        // typed out beside and under it.
        // And piece by piece: the few letters typed between two pictures
        // are too little of a box that wide to count. Read in bands while
        // it typed, 「リン行政官……あなた、自分が連邦生徒会の顔だという」
        // settled as three lines — each piece seen twice — and the later
        // ones were read beside the patch of the first.
        // The room is the box's, from where its lines begin: a piece read
        // from the middle of a line has the rest of the line, and the
        // next one, typing out to its left and under it.
        val boxLeft = dialogue.filter { it !in speakers }.minOfOrNull { it.bounds.left }
        fun typingRoom(line: GameLine): TextBounds =
            typingRoomOf(line, boxLeft, pixels.width, pixels.height)
        // And a piece of words with hiragana in it taken as a label: a
        // narration's first line, no speaker over it and no dialogue on
        // the screen before, typed out as 「活を送」 and 「いますが」, each
        // a phrase a label may be, and each settled alone. Only letters
        // appearing just after it on its row count, so a menu's label is
        // not held for art moving beside it.
        fun typingAfter(line: GameLine): TextBounds =
            typingAfterOf(line, pixels.width)
        val typing: (GameLine) -> Boolean = { line ->
            if (line in dialogue) {
                line !in speakers && stillInPieces(typingRoom(line), line.typeHeight * TYPING_PIECE_OF_HEIGHT) == false
            } else {
                line.text.any { it in 'ぁ'..'ゖ' } && line.bounds.right < pixels.width - line.typeHeight &&
                    stillInPieces(typingAfter(line), line.typeHeight * TYPING_PIECE_OF_HEIGHT) == false
            }
        }
        // For as long as typing is held back at most: art moving under
        // a translucent box would otherwise keep every reading whole.
        val typingNow = shown.any(typing)
        if (!typingNow) typingSince = 0L else if (typingSince == 0L) typingSince = typingNowMs
        typedLately = typingNow && typingNowMs - typingSince < TYPING_WHOLE_MS
        val stillWhole: (GameLine) -> Boolean = { line ->
            (if (line !in dialogue) stillOnScreen(line) else stillOnScreen(line.copy(bounds = typingRoom(line)))) && !typing(line)
        }
        val update = lines.next(shown, now = settleNowMs, sceneChanged = sceneChanged, stillOnScreen = stillWhole, typing = typing, stillInked = { gone ->
            // Still there only if its place still holds ink, and not other
            // words: a new speaker's name read in the tab before it is
            // kept left the last speaker's translation over it for four
            // frames (「雷夫」 over 「Dr.ロマン」).
            inked(pixels, gone.bounds) && read.none { otherWords(it.text, gone.text) && overlaps(it.bounds, gone.bounds) } &&
                // Nor where its pixels are no longer what they were when
                // it was published: a chat scrolled, other bubbles moved
                // into its place, nothing read there matched it, and its
                // translation stood over them for four frames — 3 s.
                !replacedSince(pixels, publishedLooks, gone.bounds)
        }, heldStill = { key ->
            publishedLooks[key]?.let { (box, then) -> GameFrameLook.lookOf(pixels, box)?.let { now -> lookDifference(then, now) <= STILL_LOOK_LUMA } } == true
        })
        update.gone.forEach { erased.remove(it) }
        update.gone.forEach { publishedLooks.remove(it); shownElements.remove(it) }
        val gone = update.gone.mapNotNull { published.remove(it) }
        return SettleBatch(update, gone)
    }

    /**
     * Builds repainted and newly settled [TextElement]s and updates published
     * tracking maps. Must only be called inside `GameTextSource.lock`.
     */
    fun buildElements(
        pixels: FramePixels,
        read: List<GameLine>,
        shown: List<GameLine>,
        dialogue: Set<GameLine>,
        speakers: Set<GameLine>,
        update: StableLines.Update,
        windowBounds: TextBounds,
        packageName: String,
        styleMemory: GameStyleMemory,
        iconBoxes: List<TextBounds>,
    ): ElementBatch {
        val roles = HashMap<TextElementId, Boolean>()
        // A row of labels of one size is set alike: one weight and one ink.
        // Each measured alone, a skill card's 「普通技能」 came out bold
        // beside three regular ones — strokes 0.18 against 0.15, either
        // side of the renderer's step. Not one box: grown to the row's,
        // a menu bar's label patch reached up over the icon above it.
        val rowOf = HashMap<String, Pair<Int, Int>>()
        for (line in shown) {
            if (line in dialogue || !GameLayout.isLabel(line.text)) continue
            val mates = shown.filter { o ->
                o !in dialogue && GameLayout.isLabel(o.text) && sameRow(o.bounds, line.bounds) &&
                    min(o.typeHeight, line.typeHeight).toDouble() / max(o.typeHeight, line.typeHeight) >= SAME_TYPE_RATIO
            }
            if (mates.size >= 3) rowOf[line.text + "@" + line.bounds.left] = mates.minOf { it.bounds.top } to mates.maxOf { it.bounds.bottom }
        }
        fun elementOf(key: String, read0: GameLine, conversational: Boolean, speaker: Boolean): TextElement {
            val line = alignToChatColumn(read0, speaker)
            // Every line read, not only those kept: a name left untranslated
            // still has ink an affiliation's patch must not grow into.
            // Remembered per row, so a label settling later on the row, or
            // on the next student's page, is set as the first ones were:
            // measured each time, strokes of one font came out 0.15–0.20,
            // either side of the renderer's step between weights.
            val seen = rowOf[read0.text + "@" + read0.bounds.left]
            val (inked, look0) = styleMemory.lookOf(pixels, line, read, iconBoxes, speaker)
            val look = styleMemory.withRowStyle(read0, seen, conversational, speaker, inked, look0)
            val siblings = if (conversational || speaker) emptyList() else shown.filter { o ->
                o !== read0 && o !in dialogue && GameLayout.isLabel(o.text) && sameRow(o.bounds, read0.bounds)
            }.sortedBy { it.bounds.left }.map { it.text }
            val element = GameElements.toElement(key, inked, look, conversational, windowBounds, packageName, session, kanaVotes, speaker = speaker, row = siblings)
            roles[element.id] = speaker
            GameFrameLook.lookOf(pixels, line.bounds)?.let { publishedLooks[key] = line.bounds to it }
            if (element.style.backdrop != null) {
                erased[key] = Erased(line, conversational, speaker, panelAround(pixels, line.bounds))
            } else {
                erased.remove(key)
            }
            return element
        }
        // The panel changed under a line that did not: a chat list's
        // selected row is shaded, and when another row was picked the
        // patches kept the old shade — a grey block on the white row
        // left behind, a white one on the row now shaded. Painted again
        // from the panel as it is now; the translation is unchanged.
        val settledKeys = update.settled.mapTo(HashSet()) { it.key }
        val repainted = erased.entries.filter { (key, e) ->
            // Only while the line itself is still read there: scrolled,
            // the panel under its old place changes too, and repainting it
            // there drew patches over the bubbles that had moved in.
            key !in settledKeys && key in published &&
                // By place, not words: a published line keeps its first reading, and
                // the row read again under a new shade read a little differently.
                // Nor by its exact box: under the new shade the recogniser's
                // box for 「ゆっくり休んでちょうだい」 began 18 px further left.
                read.any { covers(it.bounds, e.line.bounds) && abs(it.bounds.top - e.line.bounds.top) <= e.line.bounds.height / 2 } &&
                repainted(e.panel, panelAround(pixels, e.line.bounds))
        }.map { (key, e) -> elementOf(key, e.line, e.conversational, e.speaker) }
        // Every size settling now is seen before any is given out: lines
        // settle together, and the first set its size before the tallest
        // of its kind had been measured.
        update.settled.forEach { styleMemory.steadySize(it.line in speakers, it.line.typeHeight, styleMemory.emOf(it.line)) }
        val settledElements = update.settled.map { settled ->
            val element = elementOf(
                settled.key,
                settled.line,
                // A speaker's name is part of the dialogue but not a line
                // of it: sent with the story as context, 「玄龍門」 came back
                // as the last speaker's affiliation and its own, two lines.
                settled.line in dialogue && settled.line !in speakers,
                settled.line in speakers,
            )
            published[settled.key] = element.id
            settled to element
        }
        val upserted = repainted + settledElements.map { it.second }
        // Every line of the batch at its kind's weight as it stands after
        // all of them were measured, not as it stood when each was.
        val weighed = upserted.map { e ->
            val w = roles[e.id]?.let(styleMemory::weightOf)
            if (w == null || e.style.strokeWeight == w) e else e.copy(style = e.style.copy(strokeWeight = w))
        }
        if (weighed.isNotEmpty()) {
            val keyOf = published.entries.associate { (k, id) -> id to k }
            for (e in weighed) keyOf[e.id]?.let { shownElements[it] = e }
        }
        return ElementBatch(repainted, settledElements, weighed)
    }

    /**
     * Withdraws or shifts, before reading the frame, every published line whose
     * place now shows something else. Must only be called inside `GameTextSource.lock`.
     */
    fun withdrawReplaced(pixels: FramePixels): Withdrawal {
        // Only lines painted out on a plain panel: over moving art a still
        // line's place changes under it, and would be withdrawn and drawn
        // again frame after frame.
        val changed = publishedLooks.filter { (key, look) ->
            val painted = erased[key] ?: return@filter false
            if (painted.line.backdropError > GameTextFilter.MAX_BACKDROP_ERROR) return@filter false
            val now = GameFrameLook.lookOf(pixels, look.first)
            now != null && replaced(look.second, now)
        }.keys.toList()
        if (changed.isEmpty()) return Withdrawal(emptyList(), emptyList())
        // Moved, not gone: dragged slowly, a chat's lines shift a little
        // between pictures, and each was withdrawn — the original showing
        // — and published again a reading later where it had got to:
        // translation, original, translation. Where one shift up or down
        // finds every changed line's look again, they are moved there.
        // The shift found on the topmost line, checked line by line: one
        // replaced or gone off the edge does not stop the rest moving.
        val dy = sharedShift(pixels, publishedLooks, changed)
        val follows = if (dy == null) emptyList() else changed.filter { foundAt(pixels, publishedLooks, it, dy) }
        val moved = if (dy != null && follows.isNotEmpty()) {
            follows.mapNotNull { key ->
                val (box, _) = publishedLooks[key] ?: return@mapNotNull null
                val shifted = TextBounds(box.left, box.top + dy, box.right, box.bottom + dy, box.space)
                val element = shownElements[key] ?: return@mapNotNull null
                val look = GameFrameLook.lookOf(pixels, shifted) ?: return@mapNotNull null
                publishedLooks[key] = shifted to look
                erased[key]?.let { e -> erased[key] = Erased(e.line.copy(bounds = shifted), e.conversational, e.speaker, panelAround(pixels, shifted)) }
                lines.move(key, shifted)
                val b0 = element.bounds
                val next = element.copy(bounds = TextBounds(b0.left, b0.top + dy, b0.right, b0.bottom + dy, b0.space))
                shownElements[key] = next
                next
            }
        } else {
            emptyList()
        }
        val keys = changed - follows.toSet()
        lines.forget(keys)
        keys.forEach { publishedLooks.remove(it); erased.remove(it); shownElements.remove(it) }
        val removed = keys.mapNotNull { published.remove(it) }
        return Withdrawal(moved, removed)
    }

    /** Resets all session state and bumps [session]. Must only be called inside `GameTextSource.lock`. */
    fun clear() {
        published.clear()
        erased.clear()
        publishedLooks.clear()
        shownElements.clear()
        lines = StableLines()
        lastLooks = emptyMap()
        artUntil.fill(0L)
        typedLately = false
        typingSince = 0L
        otherScript = null
        latinVotes = 0.0
        kanaVotes = 0.0
        otherVotes = 0.0
        lastSelected = emptyList()
        conversation.clear()
        chatColumns.clear()
        senders.clear()
        speakerSpots = emptyList()
        session += 1
    }

    companion object {
        /** Places remembered where a speaker's name has stood. */
        const val MAX_SPEAKER_SPOTS = 4

        /** The most backdrop error a label translated before may have and still be translated; see [selectShown]. */
        const val KNOWN_LABEL_MAX_BACKDROP = 28.0

        /**
         * How long a place a conversation was in stays a place for dialogue:
         * long enough for a story's silences, short enough that a menu shown
         * after the story is not read as one.
         */
        const val CONVERSATION_KEPT_MS = 60_000L
        const val MAX_CONVERSATION_PLACES = 12

        /** How much of the script vote each frame keeps from the last: about the last 50 frames count. */
        const val SCRIPT_VOTE_DECAY = 0.98

        const val MAX_SENDERS = 32

        /** How wide each piece of a dialogue line's room is compared for typing, in its type's heights. */
        const val TYPING_PIECE_OF_HEIGHT = 2

        /** How long readings stay whole while dialogue types out: as long as `StableLines` holds a typing line back. */
        const val TYPING_WHOLE_MS = 4000L

        /** How far before a chat column's edge a message's patch starts. */
        const val COLUMN_START_SLACK_PX = 2

        /** Mostly different characters: another line, not the same one read a little differently. */
        fun otherWords(a: String, b: String): Boolean {
            val shared = a.toSet().intersect(b.toSet()).size
            return shared * 2 < minOf(a.toSet().size, b.toSet().size)
        }

        fun typingRoomOf(line: GameLine, boxLeft: Int?, frameWidth: Int, frameHeight: Int): TextBounds {
            val b = line.bounds
            val left = minOf(b.left, boxLeft ?: b.left)
            return TextBounds(left, b.top, maxOf(b.right, frameWidth - left / 2), (b.bottom + line.typeHeight * 2).coerceAtMost(frameHeight), b.space)
        }

        fun typingAfterOf(line: GameLine, frameWidth: Int): TextBounds {
            val b = line.bounds
            return TextBounds(b.right, b.top, minOf(frameWidth, b.right + line.typeHeight * TYPING_PIECE_OF_HEIGHT), b.bottom, b.space)
        }
    }
}
