package com.babel.domain.game

import com.babel.core.model.TextBounds
import com.babel.domain.game.GameFrameLook.INK_CONTRAST
import com.babel.domain.game.GameLineStyle.BADGE_COLOUR
import com.babel.domain.game.GameLineStyle.SIDE_MARGIN_PX
import com.babel.domain.game.GameLineStyle.bar
import com.babel.domain.game.GameLineStyle.inkColour
import com.babel.domain.game.GameLineStyle.inkRuns
import com.babel.domain.game.GameLineStyle.inkedColumns
import com.babel.domain.game.GameLineStyle.sameRow
import com.babel.domain.game.GameLineStyle.typeHeight
import com.babel.domain.game.GamePanelSampler.MID_LUMA
import com.babel.domain.game.GamePanelSampler.backdropError
import com.babel.domain.game.GamePixels.blue
import com.babel.domain.game.GamePixels.green
import com.babel.domain.game.GamePixels.luma
import com.babel.domain.game.GamePixels.red
import com.babel.domain.game.GameStyleMemory.Companion.FULL_WIDTH_FROM
import com.babel.domain.game.GameStyleMemory.Companion.FULL_WIDTH_MARKS
import com.babel.domain.game.GameStyleMemory.Companion.HALF_WIDTH
import com.babel.domain.game.GameStyleMemory.Companion.SAME_TYPE_RATIO
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Project-owned single recognised character/symbol from OCR, free of ML Kit types. */
data class RawSymbol(
    val text: String,
    val bounds: TextBounds?,
)

/** Project-owned word/element within a recognised OCR line, free of ML Kit types. */
data class RawElement(
    val text: String,
    val bounds: TextBounds?,
    val symbols: List<RawSymbol>,
)

/** Project-owned recognised OCR line in frame coordinates, free of ML Kit types. */
data class RawRecognisedLine(
    val text: String,
    val bounds: TextBounds?,
    val elements: List<RawElement>,
)

/**
 * Post-OCR splitting, ornament/tail stripping, fragment joining, and
 * conditional re-reading rules for recognised game lines.
 *
 * Stateful caches ([splits], [rereads]) and [iconBoxes] belong to the fixed
 * [GameLineRefiner] instance owned by [GameFrameReader]: [iconBoxes] is
 * cleared per recognised rectangle in [clearIconsIn] at the start of
 * `recognise`, and all three collections are cleared by [clear] when
 * [GameFrameReader.clear] resets the session.
 *
 * **Not thread-safe.** All three collections are read and written outside
 * `GameFrameReader.lock` by the single recognition flow (`recognise`), while
 * [iconBoxes] is additionally read inside `GameFrameReader.lock` by `readOne`
 * (`GameStyleMemory.lookOf`), and [clear] is called inside
 * `GameFrameReader.lock`.
 */
class GameLineRefiner {

    /**
     * Where icons were taken off lines' starts, kept to bound the lines'
     * patches: grown to the ink, the name's patch took the badge in again.
     */
    private val _iconBoxes = mutableListOf<TextBounds>()

    val iconBoxes: List<TextBounds>
        get() = _iconBoxes

    /** Icons are those of the area read now; elsewhere the last stand. */
    fun clearIconsIn(left: Int, top: Int, right: Int, bottom: Int) {
        _iconBoxes.removeAll { it.bottom > top && it.top < bottom && it.right > left && it.left < right }
    }

    /** Clears all cached splits, re-reads, and leading-icon bounds on session reset. */
    fun clear() {
        _iconBoxes.clear()
        splits.clear()
        rereads.clear()
    }

    /** What a line was split into last time, so a still line is not re-read every frame. */
    private val splits = object : LinkedHashMap<String, List<GameLine>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<GameLine>>?) = size > SPLIT_CACHE
    }

    /**
     * Lines read again in pieces or larger ([atTypeChange], [withLostStart]),
     * and lines looked at and left whole. Every line of a whole reading is
     * looked at, a screen holds fifty, and the pieces are read by the
     * recogniser: among [splits]' 64 they would be pushed out and read again
     * on every whole reading.
     */
    private val rereads = object : LinkedHashMap<String, List<GameLine>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<GameLine>>?) = size > REREAD_CACHE
    }

    /**
     * [lines] with what stands in a gap of a row of small labels read again,
     * larger. A student's four skill labels are set in small italic type and
     * the recogniser left out the first, 「ノーマルスキル」, on three students of
     * five: the row came out translated three of four. A gap is a label left
     * out when it is twice the row's narrowest gap and more; what is read there
     * at twice the size is added.
     */
    suspend fun withRowGapsRead(
        frame: FramePixels,
        lines: List<GameLine>,
        reread: suspend (left: Int, top: Int, right: Int, bottom: Int, scale: Int) -> String?,
    ): List<GameLine> {
        val small = lines.filter { it.typeHeight <= frame.height * SMALL_LABEL_OF_HEIGHT && GameLayout.isLabel(it.text) }
        val added = mutableListOf<GameLine>()
        val done = HashSet<GameLine>()
        for (line in small) {
            if (line in done) continue
            val row = small.filter { sameRow(it.bounds, line.bounds) && abs(it.typeHeight - line.typeHeight) <= line.typeHeight / 4 }.sortedBy { it.bounds.left }
            done += row
            if (row.size < 3) continue
            val gaps = row.zipWithNext { a, b -> b.bounds.left - a.bounds.right }
            val usual = gaps.minOrNull() ?: continue
            for ((i, gap) in gaps.withIndex()) {
                if (gap < usual * 2 + line.typeHeight * 2) continue
                val l = row[i].bounds.right + usual / 2
                val r = row[i + 1].bounds.left - usual / 2
                val t = row.minOf { it.bounds.top }
                val b = row.maxOf { it.bounds.bottom }
                // The ink's own extent, not the gap's: the columns holding ink
                // of the row's labels' colour, so the patch covers the label
                // and nothing of the cards' edges.
                val colour = inkColour(frame, row[i].bounds.left, row[i].bounds.top, row[i].bounds.right, row[i].bounds.bottom) ?: continue
                val column = IntArray(b - t)
                val inked = (l until r).filter { x ->
                    frame.getPixels(column, 0, 1, x, t, 1, b - t)
                    column.count { p ->
                        val dr = red(p) - colour[0]
                        val dg = green(p) - colour[1]
                        val db = blue(p) - colour[2]
                        dr * dr + dg * dg + db * db < LABEL_INK_DISTANCE * LABEL_INK_DISTANCE
                    } >= 2
                }
                // The widest cluster of them: a card's edge is a column or two
                // of the same grey, further off than a glyph's width.
                val clusters = mutableListOf<IntRange>()
                for (x in inked) {
                    val last = clusters.lastOrNull()
                    if (last != null && x - last.last <= line.typeHeight) clusters[clusters.lastIndex] = last.first..x else clusters += x..x
                }
                val label = clusters.maxByOrNull { it.last - it.first } ?: continue
                if (label.last - label.first < line.typeHeight * 2) continue
                val extent = TextBounds(label.first - SIDE_MARGIN_PX, t, label.last + 1 + SIDE_MARGIN_PX, b, line.bounds.space)
                // Nothing read there already, in any size: a menu bar's
                // 「ソーシャル」 stood in its row's gap, taller than its
                // neighbours, and was read again as 「シャル」.
                if (lines.any { overlaps(it.bounds, extent) }) continue
                // Read in the ink's extent alone: the whole gap took in the
                // cards' edges, read as 「1|ノーマルスキル」」.
                val rowLabels = row.joinToString("\u001f") { it.text }
                val key = "gap@${extent.left / 8},${t / 8},${extent.right / 8}:$rowLabels"
                val text = rereads[key]?.firstOrNull()?.text
                    ?: GameLayout.withoutStrayStroke((reread(extent.left, t, extent.right, b, 2) ?: "").replace(" ", ""))
                        .trim { !it.isLetterOrDigit() && it !in "(（)）" }
                        .also { rereads[key] = listOf(GameLine(it, line.bounds, 0.0)) }
                if (text.length < 2 || !GameLayout.isLabel(text)) continue
                added += GameLine(text, extent, backdropError(frame, frame.width, frame.height, extent), line.typeHeight)
            }
        }
        return lines + added
    }

    /**
     * [lines] with the pieces of one sentence the recogniser cut apart joined
     * again: two pieces on a row, of one size of type, with no more than
     * half a glyph between them, one of them a sentence. A skill's
     * description came back as 「…攻撃速度?」 and 「を30.6%増加(20秒間)/」
     * touching end to end; the two were translated apart, the first squeezed
     * into two tiny lines, and the paragraph was no longer joined line to
     * line.
     */
    suspend fun withSentencePiecesJoined(
        lines: List<GameLine>,
        reread: suspend (left: Int, top: Int, right: Int, bottom: Int, scale: Int) -> String?,
    ): List<GameLine> {
        val out = lines.toMutableList()
        var i = 0
        while (i < out.size) {
            val a = out[i]
            // Figures are set larger than the words around them, and the gap
            // before them can be a whole glyph's: 「攻撃力」 「を567増加/」.
            val b = out.firstOrNull { it !== a && sameRow(it.bounds, a.bounds) && it.bounds.left >= a.bounds.right - a.typeHeight / 4 &&
                it.bounds.left - a.bounds.right <= max(a.typeHeight, it.typeHeight) * 3 / 2 && abs(it.typeHeight - a.typeHeight) <= max(it.typeHeight, a.typeHeight) / 3 }
            val whole = b?.let { a.text.trimEnd() + it.text.trimStart() }
            // Touching, a sentence's pieces; further apart, only where a figure
            // was cut: two labels in a row are both further apart and, read
            // together, as long as a sentence.
            val close = b != null && b.bounds.left - a.bounds.right <= max(a.typeHeight, b.typeHeight) / 2
            if (b == null || whole == null || !((close && (GameLayout.isSentence(a.text) || GameLayout.isSentence(b.text) ||
                    // A figure and its unit cut at the colour change: blue 「32秒」, grey 「間)/」.
                    (a.text.any(Char::isDigit) && b.text.any { it.code >= JAPANESE_FROM }) ||
                    // and words before a blue figure: 「さらに自身の回避値」 「年33.8%増加」.
                    (b.text.any(Char::isDigit) && a.text.any { it.code >= JAPANESE_FROM }) || a.text.any { it in GameLayout.SENTENCE_MARKS } || b.text.any { it in GameLayout.SENTENCE_MARKS })) ||
                    // Or cut where a figure begins: 「さらにHP2」 「6.6%増加」.
                    // or one digit into it, the rest misread (「さらにHP2」 「年26.6%」).
                    ((b.text.trimStart().firstOrNull()?.let { it.isDigit() || it in PARTICLES } == true || a.text.trimEnd().lastOrNull()?.isDigit() == true) &&
                        a.text.any { it.code >= JAPANESE_FROM }))
            ) {
                i++
                continue
            }
            // A question mark straight before a particle was a particle cut
            // in half: 「攻撃速度を」 read 「攻撃速度?」 + 「を…」.
            val head = a.text.trimEnd().let { t -> if (t.lastOrNull()?.let { c -> c in "?？" } == true && b.text.trimStart().firstOrNull()?.let { it in PARTICLES } == true) t.dropLast(1) else t }
            val box = TextBounds(a.bounds.left, min(a.bounds.top, b.bounds.top), b.bounds.right, max(a.bounds.bottom, b.bounds.bottom), a.bounds.space)
            // Read again whole, larger: cut at a colour change, the pieces'
            // edges were misread — 「を」 as 「年」, 「増加」 as 「曽加」.
            val key = "joined@${box.left / 8},${box.top / 8},${box.right / 8}:${a.text}\u001f${b.text}"
            val again = rereads[key]?.firstOrNull()?.text
                ?: (reread(box.left, box.top, box.right, box.bottom, 2) ?: "").also { rereads[key] = listOf(GameLine(it, box, 0.0)) }
            val text = again.takeIf { it.length >= (head.length + b.text.trim().length) * 3 / 4 && it.any { c -> c.code >= JAPANESE_FROM } } ?: (head + b.text.trimStart())
            val joined = a.copy(
                text = text,
                bounds = box,
                backdropError = max(a.backdropError, b.backdropError),
                typeHeight = min(a.typeHeight, b.typeHeight),
            )
            out[i] = joined
            out.remove(b)
        }
        return out
    }

    /**
     * A sentence with figures, read again alone and larger: a skill's blue
     * figures lose a narrow digit at the normal size — 「治癒力を1955増加」 was
     * read 「…955…」 and translated so, 「MK-II」 「MK-I」. The second reading is
     * taken when it holds every figure of the first and more.
     */
    suspend fun withFiguresReadAgain(
        line: GameLine,
        reread: suspend (left: Int, top: Int, right: Int, bottom: Int, scale: Int) -> String?,
    ): GameLine {
        if (line.text.none(Char::isDigit) || !GameLayout.isSentence(line.text)) return line
        val b = line.bounds
        val key = "figures@${b.left / 8},${b.top / 8},${b.right / 8}:${line.text}"
        val digits = line.text.count(Char::isDigit)
        // More digits, every figure kept; or one stray digit fewer, glued to
        // a katakana, every real figure kept: 「49.4%加算」 was read 「49.4%カ0質算」,
        // the blue 「加」 taken for 「カ0」, and its translation said 「质量算」.
        fun figures(t: String) = Regex("""[0-9]+(?:\.[0-9]+)?""").findAll(t).map { it.value }.toList()
        fun better(again: String): Boolean {
            if (abs(again.length - line.text.length) > max(2, line.text.length / 8)) return false
            val strayIn = { t: String -> Regex("(?<=[゠-ヿ])[0-9](?![0-9.%％])").findAll(t).count() }
            // More digits, but not one glued to a katakana: read again,
            // 「49.4%加算」 became 「49.4%カ0質算」 and was taken for the better.
            if (again.count(Char::isDigit) > digits) return figures(line.text).all { it in again } && strayIn(again) <= strayIn(line.text)
            val stray = strayIn(line.text)
            val strong = figures(line.text).filter { it.length >= 2 }
            return stray > 0 && again.count(Char::isDigit) == digits - stray && strong.all { it in again } &&
                Regex("(?<=[゠-ヿ])[0-9](?![0-9.%％])").findAll(again).none()
        }
        // Alone on its own backdrop first, then larger: the 「1」 of 「1955」
        // came back alone and not at twice the size.
        val again = rereads[key]?.firstOrNull()?.text ?: run {
            val alone = reread(b.left, b.top, b.right, b.bottom, 1) ?: ""
            (if (better(alone)) alone else reread(b.left, b.top, b.right, b.bottom, 2) ?: "")
                .also { rereads[key] = listOf(GameLine(it, b, 0.0)) }
        }
        return if (better(again)) line.copy(text = again) else line
    }

    /**
     * [text] without an icon read as its first character, and [box] without
     * the icon: a role's 「◆アタッカー」, a name's affection badge as 「④」.
     * Kept, the icon was painted out with the word and the translation set
     * over where it had been.
     */
    suspend fun withoutLeadingIcon(
        frame: FramePixels,
        text: String,
        box: TextBounds,
        kana: Boolean = true,
        reread: suspend (left: Int, top: Int, right: Int, bottom: Int, scale: Int) -> String?,
    ): Pair<String, TextBounds> {
        val t = text.trimStart()
        // Or any character standing for a badge in another colour than the
        // word after it: the affection badge, a pink heart, before a
        // student's name came back 「@ナギサ」 and 「Cウイ(水着)」, and the
        // name was translated 「@渚」 with the badge painted out.
        badgeWidth(frame, t, box, kana, reread)?.let { signed ->
            val shift = abs(signed)
            _iconBoxes += TextBounds(box.left, box.top, box.left + shift, box.bottom, box.space)
            val rest = TextBounds(box.left + shift, box.top, box.right, box.bottom, box.space)
            if (signed < 0) return t to rest
            // A kana taken for the badge may not be the badge's own reading:
            // the recogniser left the heart out of 「ハナコ」 but not out of its
            // box, and the name lost its 「ハ」. What is beside the badge is
            // read again on its own.
            if (t[0].code >= JAPANESE_FROM) {
                val key = "beside@${rest.left / 8},${rest.top / 8},${rest.right / 8}:$t"
                val again = rereads[key]?.firstOrNull()?.text
                    ?: (reread(rest.left, rest.top, rest.right, rest.bottom, 1) ?: "").also { rereads[key] = listOf(GameLine(it, rest, 0.0)) }
                // Taken only if it gives the letter back: read alone, 「ホシノ」
                // came back 「ホシ.」, worse than the line without its badge.
                val without = t.drop(1).trimStart()
                if (again.length > without.length && again.endsWith(without)) return again to rest
                return without to rest
            }
            return t.drop(1).trimStart() to rest
        }
        // Or a badge's number, read as a digit or two glued to a name in
        // katakana: the affection badge's 「44」 before 「ハナコ(水着)」 came
        // back 「9ハナコ(水着)」, and the name was translated 「9花子」.
        val digits = t.takeWhile { it.isDigit() }.length
        if (digits in 1..2 && t.length > digits + 2 && t[digits] in '゠'..'ヿ' && GameLayout.isLabel(t)) {
            val shift = min(box.height, box.width / 3)
            _iconBoxes += TextBounds(box.left, box.top, box.left + shift, box.bottom, box.space)
            return t.drop(digits).trimStart() to TextBounds(box.left + shift, box.top, box.right, box.bottom, box.space)
        }
        // Or a role icon read as one hiragana before a katakana word: the
        // supporter's icon came back 「あサポータ」 and 「もサポーター」, and was
        // translated 「也支援者」. A label is not written so.
        // With a space or not after it (「あ ヒーラー」 became 「啊，治疗师」).
        val word = t.drop(1).trimStart()
        if (kana && word.length >= 4 && t[0] in 'ぁ'..'ゖ' && word.all { it in 'ァ'..'ヺ' || it == 'ー' }) {
            val shift = min(box.height, box.width / 3)
            _iconBoxes += TextBounds(box.left, box.top, box.left + shift, box.bottom, box.space)
            return word to TextBounds(box.left + shift, box.top, box.right, box.bottom, box.space)
        }
        if (t.length < 3 || !isIcon(t[0]) || !t[1].isLetter()) return text to box
        val shift = min(box.height, box.width / 3)
        _iconBoxes += TextBounds(box.left, box.top, box.left + shift, box.bottom, box.space)
        return t.drop(1).trimStart() to TextBounds(box.left + shift, box.top, box.right, box.bottom, box.space)
    }

    /**
     * How far into [box] a badge or icon before [text]'s word reaches; negative
     * when the icon is in the box but not in the text, so no letter goes with
     * it. Null when there is none.
     */
    suspend fun badgeWidth(
        frame: FramePixels,
        text: String,
        box: TextBounds,
        kana: Boolean,
        reread: suspend (left: Int, top: Int, right: Int, bottom: Int, scale: Int) -> String?,
    ): Int? {
        // Before a Japanese word only. The heart came back as 「@」, 「C」 and
        // 「ワ」 (「ワホシノ(水着)」); a kana is taken only by colour like a
        // Latin letter, and a crosshair icon before 「アタッカー」, ink of the
        // word's own colour, leaves its 「ア」 alone.
        // Two letters are enough for a kana: 「ミカ」 had the heart painted out
        // and her name drawn from its edge.
        if (text.length < 2 || text[1].isWhitespace() || text[1].code < JAPANESE_FROM) return null
        if (text.length < 3 && text[0].code < JAPANESE_FROM) return null
        // A sign — 「@」 — never begins a word; a letter might (「Cランク」),
        // so it is taken only where its ink is another colour. A quote does
        // begin one: a story's lines are set in 「"カッコイイ……。"」.
        if (!text[0].isLetterOrDigit() && text[0].code < JAPANESE_FROM) {
            return if (text[0] in LOST_START_MARKS || text[0] in OPENING_MARKS) null else min(box.height, box.width / 3)
        }
        if (box.left < 0 || box.top < 0 || box.right > frame.width || box.bottom > frame.height) return null
        // The first glyph's width against what follows, by the colour of their
        // ink: a badge is not one stretch of ink — the heart's outline, its
        // fill and its number came back as five — so it is taken by place.
        val glyph = min(box.height, box.width / 3)
        val first = inkColour(frame, box.left, box.top, box.left + glyph, box.bottom) ?: return null
        // Against the next two glyphs, not the whole rest: a name and the
        // affiliation after it in another colour were one line, and the name's
        // first letter was the colour of neither.
        val rest = inkColour(frame, box.left + glyph, box.top, min(box.right, box.left + 3 * glyph), box.bottom) ?: return null
        val d = kotlin.math.sqrt((0..2).sumOf { (first[it] - rest[it]) * (first[it] - rest[it]) })
        if (d <= BADGE_COLOUR) return null
        // A bar in another colour before a title — a pop-up's accent — is a
        // few columns of ink and a gap before the word: the title's patch
        // painted it out. Its width, and no letter lost.
        bar(frame, box)?.let { return -it }
        if (text[0].code < JAPANESE_FROM) return glyph
        if (!kana) return null
        // A kana in another colour is a badge only if, read alone, it is the
        // badge's number: 「リオ」 beside its avatar lost its 「リ」 by colour.
        val key = "badge:${text[0]}@${box.left / 8},${box.top / 8}"
        val number = rereads[key]?.firstOrNull()?.text
            ?: (reread(box.left, box.top, box.left + glyph, box.bottom, 2) ?: "").also {
                rereads[key] = listOf(GameLine(it, box, 0.0))
            }
        return when {
            number.isNotEmpty() && number.all(Char::isDigit) -> glyph
            // Nothing to read there: an icon in the box but not in the text
            // (the student list's book before 「生徒リスト」, painted out and
            // the title drawn over its place). Its width, and no letter lost.
            // An icon, not a divider: the blue bar before a list's heading
            // 「全生徒」 is a few columns of ink.
            // And read as a mark, not as nothing: alone, a kanji the line
            // begins with may read as nothing at all (「画像はイメージです」
            // lost its 「画」 to a patch).
            number.isNotBlank() && number.none(Char::isLetterOrDigit) &&
                inkedColumns(frame, box.left, box.top, box.left + glyph, box.bottom) * 2 >= glyph -> -glyph
            else -> null
        }
    }

    /**
     * [text] with a first letter the recogniser lost given back, [text] when
     * it lost none, or null when it cannot be had: a word does not begin
     * with a lengthening mark. Small italic 「ノーマルスキル」 came back
     * 「-マルスキル」 and was translated 「玛尔斯技能」, Mars skill; it is read
     * again on its own at twice the size, and a reading that still begins
     * with the mark is left untranslated rather than translated as another
     * word.
     */
    suspend fun withLostStart(
        text: String,
        box: TextBounds,
        reread: suspend (left: Int, top: Int, right: Int, bottom: Int, scale: Int) -> String?,
    ): String? {
        if (text.length < 2 || text[0] !in LOST_START_MARKS || text[1] !in '゠'..'ヿ') return text
        val key = "lost:$text@${box.left / 8},${box.top / 8}"
        rereads[key]?.let { return it.firstOrNull()?.text }
        val again = reread(box.left - box.height, box.top, box.right, box.bottom, 2)
            ?.filterNot { it.isWhitespace() }
            ?.takeIf { it.isNotEmpty() && it[0] !in LOST_START_MARKS && it.endsWith(text.drop(1)) && it.length > text.length - 1 }
        rereads[key] = listOfNotNull(again?.let { GameLine(it, box, 0.0) })
        return again
    }

    /**
     * One line of the recogniser's cut where its type changes size and
     * colour together, each piece read again on its own; null when it does
     * not. A skill's small blue-grey label in its card and the skill's name
     * in large dark type beside it came back as one line, 「ノーマルスキル決定的
     * な手がかり」, and were translated and painted as one across both. Both
     * signals, because either alone happens inside one piece of text: a
     * coloured word in a sentence, a 「……」 lower than the letters after it.
     */
    suspend fun atTypeChange(
        frame: FramePixels,
        text: String,
        box: TextBounds,
        reread: suspend (left: Int, top: Int, right: Int, bottom: Int, scale: Int) -> String?,
    ): List<Pair<String, TextBounds>>? {
        val h = box.height
        if (h <= 0 || box.left < 0 || box.top < 0 || box.right > frame.width || box.bottom > frame.height || box.width < h * MIN_SPLIT_ASPECT) return null
        val key = "size@${box.left / 8},${box.top / 8},${box.right / 8},${box.bottom / 8}:$text"
        rereads[key]?.let { cached -> return cached.takeIf { it.size > 1 }?.map { it.text to it.bounds } }
        val w = box.width
        val pixels = IntArray(w * h)
        frame.getPixels(pixels, 0, w, box.left, box.top, w, h)
        val column = DoubleArray(h)
        val tops = IntArray(w) { -1 }
        val bottoms = IntArray(w) { -1 }
        val colours = Array(w) { LongArray(4) }
        for (x in 0 until w) {
            for (y in 0 until h) column[y] = luma(pixels[y * w + x])
            val bg = column.sortedArray()[h / 2]
            for (y in 0 until h) if (abs(column[y] - bg) >= INK_CONTRAST) {
                if (tops[x] < 0) tops[x] = y
                bottoms[x] = y
                val p = pixels[y * w + x]
                colours[x][0] += red(p).toLong()
                colours[x][1] += green(p).toLong()
                colours[x][2] += blue(p).toLong()
                colours[x][3]++
            }
        }
        // Each side's type height and ink colour; null with too little ink to
        // judge. The height is the tall end of its columns' ink, not the
        // tallest: a card's slanted edge beside a label is ink from top to
        // bottom, a few columns wide.
        fun side(from: Int, to: Int): DoubleArray? {
            val heights = (from until to).filter { tops[it] >= 0 }.map { bottoms[it] - tops[it] + 1 }.sorted()
            val sum = LongArray(4)
            for (x in from until to) for (i in 0..3) sum[i] += colours[x][i]
            if (heights.size < h / 2 || sum[3] == 0L) return null
            val tall = heights[(heights.size * TYPE_HEIGHT_PERCENTILE).toInt()].toDouble()
            return doubleArrayOf(tall, sum[0].toDouble() / sum[3], sum[1].toDouble() / sum[3], sum[2].toDouble() / sum[3])
        }
        val minGap = (h * TYPE_CHANGE_GAP_OF_HEIGHT).toInt().coerceAtLeast(4)
        var cut: Pair<Int, Int>? = null
        var x = 0
        while (x < w && cut == null) {
            if (tops[x] >= 0) {
                x++
                continue
            }
            val start = x
            while (x < w && tops[x] < 0) x++
            if (x - start < minGap || start == 0 || x >= w) continue
            // The type either side of the gap, a few glyphs of it: a speaker's
            // large name further left made a small affiliation's katakana and
            // its kanji look like two sizes of type, and 「ワイルドハント芸術学院」
            // was cut in two.
            val reach = (h * TYPE_CHANGE_REACH_OF_HEIGHT).toInt()
            val a = side((start - reach).coerceAtLeast(0), start) ?: continue
            val b = side(x, (x + reach).coerceAtMost(w)) ?: continue
            val sizes = min(a[0], b[0]) / max(a[0], b[0])
            val colour = kotlin.math.sqrt((a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]) + (a[3] - b[3]) * (a[3] - b[3]))
            if (sizes in MIN_TYPE_CHANGE..MAX_TYPE_CHANGE && colour > TYPE_CHANGE_COLOUR) cut = start to x
        }
        val pieces = cut?.let { (gapStart, gapEnd) ->
            val l = reread(box.left, box.top, box.left + gapStart, box.bottom, 1)
            val r = reread(box.left + gapEnd, box.top, box.right, box.bottom, 1)
            if (l.isNullOrBlank() || r.isNullOrBlank()) null else listOf(
                GameLine(l, TextBounds(box.left, box.top, box.left + gapStart, box.bottom, box.space), 0.0),
                GameLine(r, TextBounds(box.left + gapEnd, box.top, box.right, box.bottom, box.space), 0.0),
            )
        }.orEmpty()
        rereads[key] = pieces
        return pieces.takeIf { it.size > 1 }?.map { it.text to it.bounds }
    }

    /**
     * A line set in two colours — a speaker's name and their affiliation —
     * read again piece by piece (`GameLayout.splitPoints`). The recogniser
     * returns the two as one line and one word, so the cut can only be found
     * in the pixels, and each piece's words only by reading it alone.
     */
    suspend fun splitByColour(
        frame: FramePixels,
        line: GameLine,
        reread: suspend (left: Int, top: Int, right: Int, bottom: Int, scale: Int) -> String?,
    ): List<GameLine> {
        val b = line.bounds
        if (b.width < b.height * MIN_SPLIT_ASPECT) return listOf(line)
        val key = "${line.text}@${b.left / 8},${b.top / 8},${b.right / 8}"
        splits[key]?.let { return it }

        // One cut, short of the line's end: a name and what follows it. A cut
        // further along was measured cutting a white line of dialogue in two
        // where the art behind it changed colour.
        val cuts = GameLayout.splitPoints(inkRuns(frame, b), b.height)
            .filter { it - b.left <= b.width * MAX_NAME_FRACTION }
            .take(1)
        val pieces = if (cuts.isEmpty()) {
            listOf(line)
        } else {
            val edges = listOf(b.left) + cuts + listOf(b.right)
            val read = edges.zipWithNext().mapNotNull { (l, r) ->
                if (r - l < MIN_PIECE_PX) return@mapNotNull null
                val text = reread(l, b.top, r, b.bottom, 1).orEmpty()
                if (text.isBlank()) {
                    null
                } else {
                    // Each piece's own type: an affiliation is set smaller
                    // than the name beside it.
                    val pieceBounds = TextBounds(l, b.top, r, b.bottom, b.space)
                    GameLine(text, pieceBounds, line.backdropError, typeHeight(frame, pieceBounds))
                }
            }
            // A piece that read as nothing means the cut was wrong: keep the whole.
            if (read.size == edges.size - 1) read else listOf(line)
        }
        splits[key] = pieces
        return pieces
    }

    companion object {
        /** Elements of one recognised line this far apart, against their height, are two pieces of text. */
        const val WORD_GAP_OF_HEIGHT = 0.6
        const val SYMBOL_GAP_OF_HEIGHT = 0.7
        const val WORD_PIECE_GAP = 0.4

        /** Only a line several times wider than tall can hold two pieces. */
        const val MIN_SPLIT_ASPECT = 4
        const val MIN_PIECE_PX = 24

        /** Labels whose type is at most this share of the frame's height are small; see [withRowGapsRead]. */
        const val SMALL_LABEL_OF_HEIGHT = 0.024
        const val LABEL_INK_DISTANCE = 60.0

        /** Where Japanese script starts in Unicode (CJK punctuation, kana, Han). */
        const val JAPANESE_FROM = 0x3000

        const val PARTICLES = "をがにはのでとへも"

        /** Quotes and brackets: they open a line of text, and are no badge. */
        const val OPENING_MARKS = "\"'“‘(（[［<〈《【"

        /** Marks a word cannot begin with; a reading that does lost its first letter. */
        const val LOST_START_MARKS = "-ー一―‐"

        /**
         * A change of type within a line: across a gap of this much of its
         * height, the smaller type this share of the larger. A skill's label
         * against the skill's name measured 0.40–0.41; a speaker's katakana
         * name against the kanji of a smaller affiliation 0.75–0.78, katakana
         * so much shorter than kanji that size alone does not tell them apart.
         */
        const val TYPE_CHANGE_GAP_OF_HEIGHT = 0.25
        const val MIN_TYPE_CHANGE = 0.3
        const val MAX_TYPE_CHANGE = 0.7
        const val TYPE_HEIGHT_PERCENTILE = 0.8
        const val TYPE_CHANGE_REACH_OF_HEIGHT = 2.5

        /**
         * Ink colours (0–441) this far apart along with a change of size: the
         * skill label's blue-grey against the name's dark grey measured 40–47,
         * one stretch of a guide's text against the next 31.
         */
        const val TYPE_CHANGE_COLOUR = 36.0

        /** A speaker's name takes at most this much of its line: チナツ took 45%, レイジョ 61%, 「玄龍門の構成員」 beside 「玄龍門」 over 75%. */
        const val MAX_NAME_FRACTION = 0.85
        const val SPLIT_CACHE = 64
        const val REREAD_CACHE = 512

        fun overlaps(a: TextBounds, b: TextBounds): Boolean {
            val w = minOf(a.right, b.right) - maxOf(a.left, b.left)
            val h = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
            return w > 0 && h > 0 && w.toLong() * h * 2 >= minOf(a.width.toLong() * a.height, b.width.toLong() * b.height)
        }

        /** How much of the line's end, against its height, a last mark is looked for in: about one narrow glyph. */
        const val TAIL_WIDTH_OF_HEIGHT = 0.4
        const val TAIL_MARKS = "?？>〉"

        /**
         * Less type than this in the last mark's width, and the mark was not
         * there. Measured: a tail read as a mark 0.2%; a real 「？」 the box
         * ended inside of 0.7–10%, and at 5% 「バグ？」 lost its question.
         */
        const val TAIL_MAX_INK = 0.01

        /** More ink than this in the last mark's width is a filled button; a 「？」 glyph is mostly panel. */
        const val BUTTON_INK = 0.5

        /** No ink for this much of the type's height inside a label is between two of them. */
        const val INK_GAP_OF_TYPE = 1.0
        const val MIN_GAP_SPLIT_LETTERS = 5

        private fun centerY(b: TextBounds): Int = (b.top + b.bottom) shr 1

        private fun union(a: TextBounds, b: TextBounds): TextBounds {
            if (b.isEmpty) return a
            if (a.isEmpty) return b
            return TextBounds(min(a.left, b.left), min(a.top, b.top), max(a.right, b.right), max(a.bottom, b.bottom), a.space)
        }

        /**
         * [lines] with two pieces of one word joined: on a row, of one size, no
         * more than 0.4 of the type's height apart. The recogniser came back with
         * 「エピソー」 and 「ド情報」 22 px apart on a 61 px tab, and the tab read
         * 「插曲 ド情報」, half translated. Words set side by side as separate
         * labels stand a glyph or more apart (a skill card's, two titles').
         */
        fun withWordPiecesJoined(lines: List<GameLine>): List<GameLine> {
            val out = lines.toMutableList()
            var i = 0
            while (i < out.size) {
                val a = out[i]
                val b = out.firstOrNull { o ->
                    o !== a && sameRow(o.bounds, a.bounds) && o.bounds.left >= a.bounds.right - a.typeHeight / 4 &&
                        o.bounds.left - a.bounds.right <= max(a.typeHeight, o.typeHeight) * WORD_PIECE_GAP &&
                        min(o.typeHeight, a.typeHeight).toDouble() / max(o.typeHeight, a.typeHeight) >= SAME_TYPE_RATIO &&
                        GameLayout.isLabel(a.text) && GameLayout.isLabel(o.text) &&
                        a.text.any { it.code >= JAPANESE_FROM } && o.text.any { it.code >= JAPANESE_FROM }
                }
                if (b == null) {
                    i++
                    continue
                }
                out[i] = a.copy(
                    text = a.text.trimEnd() + b.text.trimStart(),
                    bounds = TextBounds(a.bounds.left, min(a.bounds.top, b.bounds.top), b.bounds.right, max(a.bounds.bottom, b.bounds.bottom), a.bounds.space),
                    backdropError = max(a.backdropError, b.backdropError),
                    typeHeight = max(a.typeHeight, b.typeHeight),
                )
                out.remove(b)
            }
            return out
        }

        /**
         * [lines] with each bracketed part joined to the word before it on its
         * row. A full-width bracket stands half a glyph off the word, and
         * 「ハナコ(水着)」 came back as 「ハナコ」 and 「(水着)」: the name was
         * translated alone, drawn at the left of its place, and the kanji part
         * left in Japanese after a gap — 「花子　(水着)」 beside 「日奈(礼服)」,
         * read as one, in the next card.
         */
        fun withBracketedParts(lines: List<GameLine>): List<GameLine> {
            val out = lines.toMutableList()
            for (part in lines) {
                val t = part.text.trim()
                if (t.length < 3 || t.first() !in "(（" || t.last() !in ")）") continue
                val word = out.filter { it !== part && sameRow(it.bounds, part.bounds) && it.bounds.right <= part.bounds.left + part.typeHeight / 2 }
                    .maxByOrNull { it.bounds.right }
                    ?.takeIf { part.bounds.left - it.bounds.right <= max(it.typeHeight, part.typeHeight) && it.text.none { c -> c in "(（" } }
                    ?: continue
                val b = word.bounds
                val joined = word.copy(
                    text = word.text.trimEnd() + t,
                    bounds = TextBounds(b.left, min(b.top, part.bounds.top), part.bounds.right, max(b.bottom, part.bounds.bottom), b.space),
                    backdropError = max(word.backdropError, part.backdropError),
                    // The word's type: brackets stand taller than the letters.
                    typeHeight = word.typeHeight,
                )
                out[out.indexOf(word)] = joined
                out.remove(part)
            }
            return out
        }

        /**
         * One recognised line, cut where its words stand far apart.
         *
         * ML Kit groups words by height, so two buttons on one row — AUTO and MENU,
         * 120 px apart — come back as one line on some frames and two on others.
         * Each flip read as a new line, withdrew the translation and drew it again
         * (`StableLines`); a gap wider than the line's height is never inside a word.
         */
        fun separated(line: RawRecognisedLine): List<Pair<String, TextBounds>> {
            val box = line.bounds ?: return emptyList()
            atIconSymbols(line)?.let { return it }
            atSymbolGaps(line)?.let { return it }
            val elements = line.elements.filter { it.bounds != null }
            if (elements.size < 2) return listOf(line.text to box)
            val groups = mutableListOf(mutableListOf(elements.first()))
            for (e in elements.drop(1)) {
                val last = groups.last().last().bounds!!
                val now = e.bounds!!
                val gap = now.left - last.right
                // Apart, or on another baseline: a carousel's front title and the
                // one of the card behind it, 「第2部メインストーリー」 and 「トリー」,
                // came back as one line whose box spanned both cards, and the
                // translation was set across both, the next card's word in it.
                // Measured: 66 px between the two titles, glyphs of one word
                // 10–25 apart, and the line's box 101 tall around both.
                val h = min(last.height, now.height)
                // The tighter gap only for titles: a sentence's elements stand
                // apart at its commas and quotes, and cut there a story's line was
                // translated in pieces with the original showing between them.
                val limit = if (line.text.any { it in GameLayout.SENTENCE_MARKS }) box.height else min(box.height, (h * WORD_GAP_OF_HEIGHT).toInt())
                if (gap > limit || abs(centerY(now) - centerY(last)) > h / 3) groups += mutableListOf(e) else groups.last() += e
            }
            // A group with no letters — an opening bracket or quote set apart —
            // belongs to its neighbour, not on its own.
            var i = 0
            while (i < groups.size && groups.size > 1) {
                if (groups[i].none { e -> e.text.any(Char::isLetterOrDigit) }) {
                    val into = if (i + 1 < groups.size) i + 1 else i - 1
                    if (into > i) groups[into].addAll(0, groups[i]) else groups[into].addAll(groups[i])
                    groups.removeAt(i)
                } else {
                    i++
                }
            }
            if (groups.size == 1) return listOf(line.text to box)
            return groups.map { group ->
                var rect = group.first().bounds!!
                group.forEach { rect = union(rect, it.bounds!!) }
                group.joinToString(" ") { it.text } to rect
            }
        }

        /**
         * A line cut where its characters stand far apart, measured symbol by
         * symbol; null when none do. The recogniser can put a carousel's front
         * title and the end of the one behind it in a single element —
         * 「第2部メインストーリートリー」 on one frame, two elements on another —
         * and the element gap alone missed it. Glyphs of one word stand 10–25 px
         * apart at 76 px; the two titles 66.
         */
        fun atSymbolGaps(line: RawRecognisedLine): List<Pair<String, TextBounds>>? {
            val symbols = line.elements.flatMap { it.symbols }.filter { it.bounds != null }
            if (symbols.size < 4 || line.text.any { it in GameLayout.SENTENCE_MARKS }) return null
            val pieces = mutableListOf(mutableListOf(symbols.first()))
            for (sym in symbols.drop(1)) {
                val last = pieces.last().last().bounds!!
                val now = sym.bounds!!
                val h = min(last.height, now.height)
                if (h > 0 && now.left - last.right > h * SYMBOL_GAP_OF_HEIGHT) pieces += mutableListOf(sym) else pieces.last() += sym
            }
            // Each piece a word of two letters or more: a label set wide —
            // 「サポータ」 and its 「ー」 stretched to the box's end — is one word.
            if (pieces.size < 2 || pieces.any { p -> p.sumOf { sym -> sym.text.count { it.isLetterOrDigit() && it != 'ー' } } < 2 }) return null
            return pieces.map { p ->
                var rect = p.first().bounds!!
                p.forEach { rect = union(rect, it.bounds!!) }
                p.joinToString("") { it.text } to rect
            }
        }

        /**
         * A line cut at icons the recogniser read as characters inside it, each
         * piece boxed by its own characters; null when there are none. A
         * student's 「(臨戦)」, her rarity stars and her 「STRIKER」 badge came back
         * as one line, 「(臨戦)★食★STRIKE」, and the bracketed part was never
         * joined to the name before it.
         */
        fun atIconSymbols(line: RawRecognisedLine): List<Pair<String, TextBounds>>? {
            val first = line.text.indexOfFirst(::isIcon)
            if (first <= 0) return null
            class Piece(val text: StringBuilder, var bounds: TextBounds)
            val pieces = mutableListOf<Piece>()
            var open: Piece? = null
            for (element in line.elements) {
                var newElement = true
                for (symbol in element.symbols) {
                    val box = symbol.bounds ?: continue
                    if (symbol.text.any(::isIcon)) {
                        open = null
                        continue
                    }
                    val current = open ?: Piece(StringBuilder(), box).also { pieces += it; open = it }
                    // Latin words keep the space the recogniser put between them.
                    if (newElement && current.text.lastOrNull()?.let { it.code < 0x80 && it.isLetterOrDigit() } == true && symbol.text.first().code < 0x80) current.text.append(' ')
                    newElement = false
                    current.text.append(symbol.text)
                    current.bounds = union(current.bounds, box)
                }
            }
            val kept = pieces.filter { it.text.any(Char::isLetterOrDigit) }
            return kept.map { it.text.toString() to it.bounds }.takeIf { it.isNotEmpty() }
        }

        /**
         * A label cut where its ink stops for longer than a word ever does: two
         * tabs' names side by side — 「ノーマルスキル」 and 「パッシブスキル+」 — read
         * as one run of letters, translated as one, and set squeezed across both
         * tabs and the border between them. Glyphs of a word stand a fraction of
         * the type apart; [INK_GAP_OF_TYPE] of it, inked nowhere, is between
         * words. Each piece takes the letters its share of the width holds.
         */
        fun atInkGaps(frame: FramePixels, line: GameLine): List<GameLine> {
            // Never a sentence: words in a line of dialogue stand apart too. Nor
            // Latin words, spaced as a sentence's are. A space between Japanese
            // words is two labels: 「ノーマルスキル+ パッシブスキル+」, two skill
            // cards, came back one line and was drawn as one across both.
            val latinSpace = line.text.indices.any { i -> line.text[i] == ' ' && (line.text.getOrNull(i - 1)?.code ?: 0) < 0x80 && (line.text.getOrNull(i + 1)?.code ?: 0) < 0x80 }
            // Two marked labels read as one, a stray 「!」 at the end: 「ノーマルスキル+
            // パッシブスキル+!」 was taken for a sentence and translated as one,
            // with a character's name in it. A 「!」 after a 「+」 is no sentence's.
            val marks = line.text.trimEnd().let { t -> if (Regex("[+＋][!！]$").containsMatchIn(t)) t.dropLast(1) else t }
            if (line.text.length < MIN_GAP_SPLIT_LETTERS || latinSpace || marks.any { it in GameLayout.SENTENCE_MARKS }) return listOf(line)
            val b = line.bounds
            if (b.left < 0 || b.right > frame.width || b.top < 0 || b.bottom > frame.height || b.width < 8) return listOf(line)
            val h = b.height
            val column = IntArray(h)
            val middle = IntArray(b.width).also { frame.getPixels(it, 0, b.width, b.left, b.top + h / 2, b.width, 1) }
                .map { luma(it) }.sorted()[b.width / 2]
            val inked = BooleanArray(b.width) { x ->
                frame.getPixels(column, 0, 1, b.left + x, b.top, 1, h)
                column.count { abs(luma(it) - middle) >= INK_CONTRAST } >= 2
            }
            val minGap = (line.typeHeight * INK_GAP_OF_TYPE).toInt().coerceAtLeast(4)
            val first = inked.indexOfFirst { it }
            val last = inked.indexOfLast { it }
            if (first < 0) return listOf(line)
            val cuts = mutableListOf<Pair<Int, Int>>()
            var x = first
            while (x <= last) {
                if (inked[x]) { x++; continue }
                val start = x
                while (x <= last && !inked[x]) x++
                if (x - start >= minGap) cuts += start to x
            }
            if (cuts.isEmpty()) return listOf(line)
            // Letters by width: each piece gets the characters its ink spans.
            val inkWidth = (last - first + 1).toDouble()
            val n = line.text.length
            val edges = listOf(first) + cuts.flatMap { listOf(it.first, it.second) } + listOf(last + 1)
            val out = mutableListOf<GameLine>()
            var from = 0
            for (i in edges.indices step 2) {
                val l = edges[i]
                val r = edges[i + 1]
                val to = if (i + 2 >= edges.size) n else (n * ((r - first + (edges.getOrNull(i + 2) ?: r) - first) / 2.0) / inkWidth).roundToIntSafe().coerceIn(from + 1, n)
                // A divider between the two read as a stroke goes with neither.
                val text = GameLayout.withoutStrayStroke(line.text.substring(from, to).trim())
                from = to
                if (text.none(Char::isLetterOrDigit)) continue
                out += line.copy(text = text, bounds = TextBounds(b.left + l, b.top, b.left + r, b.bottom, b.space))
            }
            return if (out.size >= 2) out else listOf(line)
        }

        private fun Double.roundToIntSafe(): Int = kotlin.math.round(this).toInt()

        /**
         * A line cut where icons read as characters stand inside it: a student's
         * 「(臨戦)」, her rarity stars and her 「STRIKER」 badge came back as one
         * line, 「(臨戦)★食★STRIKE」, and the bracketed part was never joined to
         * the name before it. The letters before the icons keep the width their
         * characters take, full or half, to the column with the least ink near
         * there; what follows the icons goes with them.
         */
        fun atIcons(frame: FramePixels, line: GameLine): List<GameLine> {
            val t = line.text
            val first = t.indexOfFirst(::isIcon)
            if (first <= 0 || t.substring(0, first).none(Char::isLetter)) return listOf(line)
            val b = line.bounds
            if (b.left < 0 || b.right > frame.width || b.top < 0 || b.bottom > frame.height) return listOf(line)
            fun units(text: String) = text.sumOf { c -> if (c.isWhitespace()) 0.0 else if (c.code >= FULL_WIDTH_FROM || c in FULL_WIDTH_MARKS || isIcon(c)) 1.0 else HALF_WIDTH }
            val em = b.width / units(t).coerceAtLeast(1.0)
            val estimate = b.left + (em * units(t.substring(0, first))).toInt()
            val column = IntArray(b.height)
            val middle = IntArray(b.width).also { frame.getPixels(it, 0, b.width, b.left, b.top + b.height / 2, b.width, 1) }
                .map { luma(it) }.sorted()[b.width / 2]
            val reach = (em / 2).toInt().coerceAtLeast(1)
            val end = ((estimate - reach).coerceAtLeast(b.left + 1)..(estimate + reach).coerceAtMost(b.right - 1)).minByOrNull { x ->
                frame.getPixels(column, 0, 1, x, b.top, 1, b.height)
                column.count { abs(luma(it) - middle) >= INK_CONTRAST } * 4 + abs(x - estimate) / reach.toDouble()
            } ?: return listOf(line)
            return listOf(GameLine(t.substring(0, first).trim(), TextBounds(b.left, b.top, end, b.bottom, b.space), line.backdropError, line.typeHeight))
        }

        /**
         * A line cut where the recogniser read a divider as a bar: two tabs side
         * by side came back as 「ノーマルスキル||バッシブスキル+」 on one frame and
         * as one run of letters on the next, and the two readings took turns.
         * Each piece gets its share of the box by its characters.
         */
        fun atDividers(line: GameLine): List<GameLine> {
            val pieces = line.text.split('|', '｜').map { it.trim() }.filter { it.any(Char::isLetter) }
            if (pieces.size < 2 || pieces.any { GameLayout.isSentence(it) }) return listOf(line)
            val total = line.text.length.toDouble()
            val out = mutableListOf<GameLine>()
            var at = 0
            for (piece in pieces) {
                val start = line.text.indexOf(piece, at).coerceAtLeast(at)
                val end = start + piece.length
                at = end
                val l = line.bounds.left + (line.bounds.width * start / total).toInt()
                val r = line.bounds.left + (line.bounds.width * end / total).toInt()
                out += line.copy(text = GameLayout.withoutStrayStroke(piece), bounds = TextBounds(l, line.bounds.top, r, line.bounds.bottom, line.bounds.space))
            }
            return out
        }

        fun isIcon(c: Char): Boolean = c in '①'..'⓿' || c in '■'..'◿' || c in '☀'..'⛿' ||
            c in '⊕'..'⊙' || c in '❤'..'❥' || c in '㉑'..'㉟' || c in '㊱'..'㊿'

        /**
         * [text] without a last mark that was never there: the tail of a chat
         * bubble the text nearly fills. MomoTalk's 「それはよかった」 was read now
         * and then as 「それはよかった?」 — the box the same, its end on the
         * bubble's edge and the pointed tail past it — and translated as a
         * question. A real 「?」 has type in the line's last glyph's width; there
         * a read mark has nothing but the page running in from the box's end.
         */
        fun withoutTail(frame: FramePixels, text: String, box: TextBounds): Pair<String, TextBounds> {
            val trimmed = text.trimEnd()
            val last = trimmed.lastOrNull() ?: return text to box
            if (last !in TAIL_MARKS || trimmed.length < 2) return text to box
            val tail = (box.height * TAIL_WIDTH_OF_HEIGHT).toInt().coerceAtMost(box.width / 3)
            if (tail < 2 || box.left < 0 || box.right > frame.width || box.top < 2 || box.bottom + 1 >= frame.height) return text to box
            // The panel as the middle of everything in the line before its end:
            // type is the lesser part of a line's area. Not just above and below
            // it — a bubble the text nearly fills has the page there, its white
            // type read as no ink, and a real 「？」 in 「バグ？」 was taken for a tail.
            val body = IntArray(box.width - tail)
            val lumas = mutableListOf<Double>()
            for (y in box.top until box.bottom step 2) {
                frame.getPixels(body, 0, body.size, box.left, y, body.size, 1)
                for (x in body.indices step 2) lumas += luma(body[x])
            }
            val panel = lumas.sorted()[lumas.size / 2]
            val sign = if (panel < MID_LUMA) 1.0 else -1.0
            val row = IntArray(tail)
            var ink = 0
            var filled = 0
            for (y in box.top until box.bottom) {
                frame.getPixels(row, 0, tail, box.right - tail, y, tail, 1)
                val inked = BooleanArray(tail) { (luma(row[it]) - panel) * sign >= INK_CONTRAST }
                filled += inked.count { it }
                // Not what runs in from the box's end: the page past the bubble.
                var end = tail
                while (end > 0 && inked[end - 1]) end--
                for (x in 0 until end) if (inked[x]) ink++
            }
            val share = ink.toDouble() / (tail * box.height)
            // Filled: a help button, a dark square with a light 「?」 in it, read
            // as the word's question. 「生徒?」 over the student list was taken
            // for a sentence and translated 「学生?|」. The button is not the
            // word's, so its place leaves the box.
            if (filled.toDouble() / (tail * box.height) >= BUTTON_INK && last in "?？") {
                val column = IntArray(box.height)
                var x = box.right - 1
                while (x > box.left + box.width / 2) {
                    frame.getPixels(column, 0, 1, x, box.top, 1, box.height)
                    if (column.count { (luma(it) - panel) * sign >= INK_CONTRAST } * 2 < box.height) break
                    x--
                }
                // Past the button's own edge, and the gap before it.
                while (x > box.left + box.width / 2) {
                    frame.getPixels(column, 0, 1, x, box.top, 1, box.height)
                    if (column.any { (luma(it) - panel) * sign >= INK_CONTRAST }) break
                    x--
                }
                return trimmed.dropLast(1).trimEnd() to TextBounds(box.left, box.top, x + 1, box.bottom, box.space)
            }
            if (share >= TAIL_MAX_INK) return text to box
            return trimmed.dropLast(1).trimEnd() to box
        }
    }
}
