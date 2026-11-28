package com.localfirst.assistant.ui.genui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.localfirst.assistant.genui.UiAction
import com.localfirst.assistant.genui.UiElement
import com.localfirst.assistant.genui.UiFormat
import com.localfirst.assistant.ui.NativeResponseContent
import com.localfirst.assistant.ui.theme.LocalFridayPalette

private fun istr(v: Any?): String = when (v) {
    null -> ""
    is Double -> UiFormat.number(v)
    is Number -> UiFormat.number(v.toDouble())
    else -> v.toString()
}

private fun ilist(v: Any?): List<Any?> = (v as? List<*>).orEmpty()

internal fun registerInteractive() {
    GenUiRegistry.register("compare") { e -> CompareBoard(e) }
    GenUiRegistry.register("kanban") { e -> KanbanBoard(e) }
    GenUiRegistry.register("flashcard") { e -> FlashcardDeck(e) }
    GenUiRegistry.register("quiz") { e -> InteractiveQuiz(e) }
    GenUiRegistry.register("diff") { e -> DiffViewer(e) }
    GenUiRegistry.register("accordion") { e -> AccordionView(e) }
    GenUiRegistry.register("choices") { e -> ChoicesCards(e) }
}

// ---- <compare> ------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CompareBoard(e: UiElement) {
    val context = LocalGenUi.current
    val items = ilist(e.props["items"]).mapNotNull { it as? Map<*, *> }
    if (items.isEmpty()) return
    val highlightName = e.string("highlight")
    val onSelect = e.callback("onSelect")
    val selectedKey = "${e.key}:selected"
    var selected by remember(e.key) { mutableStateOf(context.fields?.get(selectedKey) as? String) }
    val accent = tokenColor("accent") ?: MaterialTheme.colorScheme.primary
    val (okBg, okFg) = tone("success")
    val (badBg, badFg) = tone("danger")

    Column(Modifier.layout(e).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        e.string("title")?.let { Text(it, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items.forEachIndexed { idx, item ->
                val title = istr(item["title"]).ifBlank { "Option ${idx + 1}" }
                val subtitle = istr(item["subtitle"])
                val badge = istr(item["badge"])
                val price = istr(item["price"])
                val score = istr(item["score"])
                val isHighlight = item["highlight"] == true || (highlightName != null && highlightName.equals(title, ignoreCase = true))
                val isPicked = selected == title
                val pros = ilist(item["pros"]).map(::istr).filter { it.isNotBlank() }
                val cons = ilist(item["cons"]).map(::istr).filter { it.isNotBlank() }
                val specs = (item["specs"] as? Map<*, *>).orEmpty()
                val actionLabel = istr(item["action"]).ifBlank { if (isPicked) "Selected" else "Choose" }

                Surface(
                    modifier = Modifier.width(248.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = if (isHighlight || isPicked) accent.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(
                        if (isHighlight || isPicked) 1.5.dp else 1.dp,
                        if (isHighlight || isPicked) accent else MaterialTheme.colorScheme.outlineVariant,
                    ),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            if (badge.isNotBlank()) {
                                val (bBg, bFg) = tone(if (isHighlight) "accent" else "info")
                                Text(
                                    badge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = bFg,
                                    modifier = Modifier.clip(RoundedCornerShape(50)).background(bBg).padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            } else Spacer(Modifier.width(1.dp))
                            if (score.isNotBlank()) {
                                Text(score, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = accent)
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (price.isNotBlank()) Text(price, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = accent)
                        }
                        if (specs.isNotEmpty()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                specs.entries.take(6).forEach { (k, v) ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(istr(k), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(istr(v), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                        }
                        if (pros.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                pros.forEach { pro ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                                        Text("+", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = okFg,
                                            modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(okBg).padding(horizontal = 4.dp))
                                        Text(pro, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                        if (cons.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                cons.forEach { con ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                                        Text("−", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = badFg,
                                            modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(badBg).padding(horizontal = 4.dp))
                                        Text(con, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                selected = title
                                context.fields?.set(selectedKey, title)
                                if (onSelect != null) context.dispatch(onSelect, listOf(title, idx))
                                else context.act(UiAction.NewTurn("Let's go with $title"))
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(actionLabel) }
                    }
                }
            }
        }
    }
}

// ---- <kanban> -------------------------------------------------------------------------------------

private data class KanbanCardData(val id: String, val title: String, val subtitle: String, val tag: String)
private data class KanbanColData(val id: String, val title: String, val tone: String?, val items: List<KanbanCardData>)

@Composable
private fun KanbanBoard(e: UiElement) {
    val context = LocalGenUi.current
    val initialCols = remember(e.key, e.props["columns"]) {
        ilist(e.props["columns"]).mapIndexedNotNull { ci, raw ->
            val m = raw as? Map<*, *> ?: return@mapIndexedNotNull null
            val colId = istr(m["id"]).ifBlank { "col-$ci" }
            val items = ilist(m["items"]).mapIndexedNotNull { ii, iraw ->
                when (iraw) {
                    is Map<*, *> -> KanbanCardData(
                        id = istr(iraw["id"]).ifBlank { "$colId-item-$ii" },
                        title = istr(iraw["title"]).ifBlank { istr(iraw["name"]) },
                        subtitle = istr(iraw["subtitle"]).ifBlank { istr(iraw["detail"]) },
                        tag = istr(iraw["tag"]).ifBlank { istr(iraw["priority"]) },
                    )
                    else -> KanbanCardData("$colId-item-$ii", istr(iraw), "", "")
                }
            }.filter { it.title.isNotBlank() }
            KanbanColData(colId, istr(m["title"]).ifBlank { "Column ${ci + 1}" }, m["tone"]?.toString(), items)
        }
    }
    if (initialCols.isEmpty()) return

    val storeKey = "${e.key}:kanban"
    // Persisted map of cardId -> columnIndex
    val savedPositions = remember(e.key) {
        @Suppress("UNCHECKED_CAST")
        (context.fields?.get(storeKey) as? Map<String, Any?>).orEmpty().mapNotNull { (k, v) ->
            (v as? Number)?.toInt()?.let { k to it }
        }.toMap()
    }
    var positions by remember(e.key) {
        val base = LinkedHashMap<String, Int>()
        initialCols.forEachIndexed { ci, col -> col.items.forEach { card -> base[card.id] = savedPositions[card.id]?.coerceIn(0, initialCols.lastIndex) ?: ci } }
        mutableStateOf<Map<String, Int>>(base)
    }
    val allCards = remember(initialCols) { initialCols.flatMap { it.items } }

    fun move(cardId: String, targetCol: Int) {
        val clamped = targetCol.coerceIn(0, initialCols.lastIndex)
        val next = positions + (cardId to clamped)
        positions = next
        context.fields?.set(storeKey, next)
    }

    Column(Modifier.layout(e).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        e.string("title")?.let { Text(it, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            initialCols.forEachIndexed { ci, col ->
                val colCards = allCards.filter { positions[it.id] == ci }
                val (badgeBg, badgeFg) = tone(col.tone ?: "neutral")
                Surface(
                    modifier = Modifier.width(232.dp),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(col.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text(
                                "${colCards.size}",
                                style = MaterialTheme.typography.labelSmall,
                                color = badgeFg,
                                modifier = Modifier.clip(RoundedCornerShape(50)).background(badgeBg).padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                        if (colCards.isEmpty()) {
                            Text("No items", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 8.dp))
                        } else {
                            colCards.forEach { card ->
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(card.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                        if (card.subtitle.isNotBlank()) {
                                            Text(card.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                            if (card.tag.isNotBlank()) {
                                                Text(
                                                    card.tag,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 6.dp, vertical = 2.dp),
                                                )
                                            } else Spacer(Modifier.width(1.dp))
                                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                if (ci > 0) {
                                                    Text(
                                                        "←",
                                                        style = MaterialTheme.typography.labelLarge,
                                                        color = tokenColor("accent") ?: MaterialTheme.colorScheme.primary,
                                                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { move(card.id, ci - 1) }.padding(horizontal = 6.dp, vertical = 2.dp),
                                                    )
                                                }
                                                if (ci < initialCols.lastIndex) {
                                                    Text(
                                                        "→",
                                                        style = MaterialTheme.typography.labelLarge,
                                                        color = tokenColor("accent") ?: MaterialTheme.colorScheme.primary,
                                                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { move(card.id, ci + 1) }.padding(horizontal = 6.dp, vertical = 2.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---- <flashcard> ----------------------------------------------------------------------------------

@Composable
private fun FlashcardDeck(e: UiElement) {
    val context = LocalGenUi.current
    val cards = ilist(e.props["cards"]).mapNotNull { it as? Map<*, *> }
    if (cards.isEmpty()) return
    val idxKey = "${e.key}:idx"
    val masteredKey = "${e.key}:mastered"
    var index by remember(e.key) { mutableIntStateOf(((context.fields?.get(idxKey) as? Number)?.toInt() ?: 0).coerceIn(0, cards.lastIndex)) }
    var flipped by remember(e.key, index) { mutableStateOf(false) }
    var showHint by remember(e.key, index) { mutableStateOf(false) }
    var mastered by remember(e.key) {
        val saved = (context.fields?.get(masteredKey) as? List<*>).orEmpty().mapNotNull { (it as? Number)?.toInt() }.toSet()
        mutableStateOf(saved)
    }

    val card = cards[index.coerceIn(0, cards.lastIndex)]
    val front = istr(card["front"]).ifBlank { istr(card["question"]) }
    val back = istr(card["back"]).ifBlank { istr(card["answer"]) }
    val hint = istr(card["hint"])
    val accent = tokenColor("accent") ?: MaterialTheme.colorScheme.primary
    val (okBg, okFg) = tone("success")

    fun setIdx(next: Int) {
        val c = next.coerceIn(0, cards.lastIndex)
        index = c
        context.fields?.set(idxKey, c)
    }

    Surface(
        modifier = Modifier.layout(e).fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(e.string("title") ?: "Flashcards", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text("${mastered.size}/${cards.size} mastered · ${index + 1}/${cards.size}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LinearProgressIndicator(
                progress = { mastered.size.toFloat() / cards.size.coerceAtLeast(1) },
                modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                color = okFg,
            )
            Surface(
                onClick = { flipped = !flipped },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = if (flipped) accent.copy(alpha = 0.09f) else MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, if (flipped) accent else MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (flipped) "ANSWER" else "QUESTION · TAP TO FLIP",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (flipped) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(if (flipped) back else front, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                }
            }
            if (!flipped && hint.isNotBlank()) {
                if (showHint) {
                    Text("Hint: $hint", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    TextButton(onClick = { showHint = true }) { Text("Show hint") }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { setIdx(index - 1) }, enabled = index > 0) { Text("Prev") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val next = mastered - index
                        mastered = next
                        context.fields?.set(masteredKey, next.toList())
                        if (index < cards.lastIndex) setIdx(index + 1)
                    }) { Text("Review") }
                    Button(onClick = {
                        val next = mastered + index
                        mastered = next
                        context.fields?.set(masteredKey, next.toList())
                        if (index < cards.lastIndex) setIdx(index + 1)
                    }) { Text(if (index in mastered) "Mastered" else "Got it") }
                }
                TextButton(onClick = { setIdx(index + 1) }, enabled = index < cards.lastIndex) { Text("Next") }
            }
        }
    }
}

// ---- <quiz> ---------------------------------------------------------------------------------------

@Composable
private fun InteractiveQuiz(e: UiElement) {
    val context = LocalGenUi.current
    val questions = ilist(e.props["questions"]).mapNotNull { it as? Map<*, *> }
    if (questions.isEmpty()) return
    val storeKey = "${e.key}:quiz"
    var picks by remember(e.key) {
        @Suppress("UNCHECKED_CAST")
        val saved = (context.fields?.get(storeKey) as? Map<String, Any?>).orEmpty().mapNotNull { (k, v) ->
            k.toIntOrNull()?.let { qi -> (v as? Number)?.toInt()?.let { oi -> qi to oi } }
        }.toMap()
        mutableStateOf(saved)
    }
    val (okBg, okFg) = tone("success")
    val (badBg, badFg) = tone("danger")

    fun correctIndex(q: Map<*, *>, options: List<String>): Int {
        val ans = q["answer"]
        return when (ans) {
            is Number -> ans.toInt()
            is String -> ans.toIntOrNull() ?: options.indexOfFirst { it.equals(ans, ignoreCase = true) }
            else -> -1
        }
    }

    val score = questions.indices.count { qi ->
        val q = questions[qi]
        val opts = ilist(q["options"]).map(::istr)
        picks[qi] != null && picks[qi] == correctIndex(q, opts)
    }

    Surface(
        modifier = Modifier.layout(e).fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(e.string("title") ?: "Quiz", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Score: $score/${questions.size}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = if (picks.size == questions.size) okFg else MaterialTheme.colorScheme.onSurfaceVariant)
                    if (picks.isNotEmpty()) {
                        TextButton(onClick = { picks = emptyMap(); context.fields?.set(storeKey, emptyMap<String, Int>()) }) { Text("Retry") }
                    }
                }
            }
            questions.forEachIndexed { qi, q ->
                val opts = ilist(q["options"]).map(::istr)
                val correct = correctIndex(q, opts)
                val picked = picks[qi]
                val explanation = istr(q["explanation"])
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${qi + 1}. ${istr(q["question"])}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                    opts.forEachIndexed { oi, opt ->
                        val isPicked = picked == oi
                        val isRight = picked != null && oi == correct
                        val isWrong = isPicked && oi != correct
                        val bg = when {
                            isRight -> okBg
                            isWrong -> badBg
                            else -> MaterialTheme.colorScheme.surface
                        }
                        val border = when {
                            isRight -> okFg
                            isWrong -> badFg
                            else -> MaterialTheme.colorScheme.outlineVariant
                        }
                        Surface(
                            onClick = {
                                val next = picks + (qi to oi)
                                picks = next
                                context.fields?.set(storeKey, next.mapKeys { it.key.toString() })
                            },
                            enabled = picked == null,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = bg,
                            border = BorderStroke(1.dp, border),
                        ) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(opt, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                if (isRight) Text("✓", color = okFg, fontWeight = FontWeight.Bold)
                                else if (isWrong) Text("✕", color = badFg, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    if (picked != null && explanation.isNotBlank()) {
                        Text(explanation, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 2.dp))
                    }
                }
            }
        }
    }
}

// ---- <diff> ---------------------------------------------------------------------------------------

private data class DiffLine(val kind: Char, val text: String)

private fun computeLineDiff(before: String, after: String): List<DiffLine> {
    val a = if (before.isEmpty()) emptyList() else before.lines()
    val b = if (after.isEmpty()) emptyList() else after.lines()
    // Cap DP table for very large inputs so diff stays fast on mobile.
    if (a.size * b.size > 40_000) {
        return a.map { DiffLine('-', it) } + b.map { DiffLine('+', it) }
    }
    val dp = Array(a.size + 1) { IntArray(b.size + 1) }
    for (i in a.lastIndex downTo 0) {
        for (j in b.lastIndex downTo 0) {
            dp[i][j] = if (a[i] == b[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
        }
    }
    val out = ArrayList<DiffLine>(a.size + b.size)
    var i = 0; var j = 0
    while (i < a.size && j < b.size) {
        when {
            a[i] == b[j] -> { out += DiffLine(' ', a[i]); i++; j++ }
            dp[i + 1][j] >= dp[i][j + 1] -> { out += DiffLine('-', a[i]); i++ }
            else -> { out += DiffLine('+', b[j]); j++ }
        }
    }
    while (i < a.size) { out += DiffLine('-', a[i]); i++ }
    while (j < b.size) { out += DiffLine('+', b[j]); j++ }
    return out
}

@Composable
private fun DiffViewer(e: UiElement) {
    val clipboard = LocalClipboardManager.current
    val before = e.string("before").orEmpty()
    val after = e.string("after").orEmpty()
    val lines = remember(before, after) { computeLineDiff(before, after) }
    val added = remember(lines) { lines.count { it.kind == '+' } }
    val removed = remember(lines) { lines.count { it.kind == '-' } }
    val dark = LocalFridayPalette.current.dark
    val addBg = if (dark) Color(0xFF173122) else Color(0xFFE6F6EC)
    val addFg = if (dark) Color(0xFF7EE2A8) else Color(0xFF146C38)
    val delBg = if (dark) Color(0xFF3A1A1E) else Color(0xFFFDEAEA)
    val delFg = if (dark) Color(0xFFF58D8D) else Color(0xFFB3261E)

    Surface(
        modifier = Modifier.layout(e).fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(e.string("title") ?: e.string("language") ?: "Diff", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text("+$added ", style = MaterialTheme.typography.labelSmall, color = addFg)
                Text("-$removed", style = MaterialTheme.typography.labelSmall, color = delFg)
                TextButton(onClick = { clipboard.setText(AnnotatedString(after)) }) { Text("Copy") }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 6.dp)) {
                lines.forEach { line ->
                    val bg = when (line.kind) { '+' -> addBg; '-' -> delBg; else -> Color.Transparent }
                    val fg = when (line.kind) { '+' -> addFg; '-' -> delFg; else -> MaterialTheme.colorScheme.onSurface }
                    Text(
                        "${line.kind} ${line.text}",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = fg,
                        modifier = Modifier.fillMaxWidth().background(bg).padding(horizontal = 10.dp, vertical = 1.dp),
                    )
                }
            }
        }
    }
}

// ---- <accordion> ----------------------------------------------------------------------------------

@Composable
private fun AccordionView(e: UiElement) {
    val context = LocalGenUi.current
    val items = ilist(e.props["items"]).mapNotNull { it as? Map<*, *> }
    if (items.isEmpty()) {
        GenBlocks(e.children)
        return
    }
    val multiple = e.bool("multiple") != false
    val storeKey = "${e.key}:acc"
    var openSet by remember(e.key) {
        val saved = (context.fields?.get(storeKey) as? List<*>)?.mapNotNull { (it as? Number)?.toInt() }?.toSet()
        val initial = saved ?: items.mapIndexedNotNull { i, m -> if (m["defaultOpen"] == true) i else null }.toSet()
        mutableStateOf(initial)
    }

    Surface(
        modifier = Modifier.layout(e).fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column {
            items.forEachIndexed { idx, item ->
                val isOpen = idx in openSet
                val title = istr(item["title"])
                val subtitle = istr(item["subtitle"])
                val badge = istr(item["badge"])
                val content = istr(item["content"])
                if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            val next = when {
                                isOpen -> openSet - idx
                                multiple -> openSet + idx
                                else -> setOf(idx)
                            }
                            openSet = next
                            context.fields?.set(storeKey, next.toList())
                        }.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (badge.isNotBlank()) {
                            val (bBg, bFg) = tone("neutral")
                            Text(badge, style = MaterialTheme.typography.labelSmall, color = bFg,
                                modifier = Modifier.clip(RoundedCornerShape(50)).background(bBg).padding(horizontal = 7.dp, vertical = 2.dp))
                        }
                        Text(if (isOpen) "▾" else "▸", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    AnimatedVisibility(visible = isOpen) {
                        Box(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 12.dp)) {
                            NativeResponseContent(content)
                        }
                    }
                }
            }
        }
    }
}

// ---- <choices> ------------------------------------------------------------------------------------

@Composable
private fun ChoicesCards(e: UiElement) {
    val context = LocalGenUi.current
    val options = ilist(e.props["options"])
    if (options.isEmpty()) return
    val onSelect = e.callback("onSelect")
    val storeKey = "${e.key}:choice"
    var chosen by remember(e.key) { mutableStateOf(context.fields?.get(storeKey) as? String) }
    val accent = tokenColor("accent") ?: MaterialTheme.colorScheme.primary

    Column(Modifier.layout(e).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        e.string("prompt")?.let { Text(it, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium) }
        options.forEachIndexed { idx, raw ->
            val (label, desc, badge, value) = when (raw) {
                is Map<*, *> -> {
                    val l = istr(raw["label"]).ifBlank { istr(raw["title"]).ifBlank { istr(raw["value"]) } }
                    val d = istr(raw["description"]).ifBlank { istr(raw["subtitle"]) }
                    val b = istr(raw["badge"])
                    val v = istr(raw["value"]).ifBlank { l }
                    listOf(l, d, b, v)
                }
                else -> {
                    val s = istr(raw)
                    listOf(s, "", "", s)
                }
            }
            if (label.isBlank()) return@forEachIndexed
            val isChosen = chosen == value
            Surface(
                onClick = {
                    chosen = value
                    context.fields?.set(storeKey, value)
                    if (onSelect != null) context.dispatch(onSelect, listOf(value, idx))
                    else context.act(UiAction.NewTurn(value))
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = if (isChosen) accent.copy(alpha = 0.1f) else MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(if (isChosen) 1.5.dp else 1.dp, if (isChosen) accent else MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        if (desc.isNotBlank()) Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (badge.isNotBlank()) {
                        val (bBg, bFg) = tone("accent")
                        Text(badge, style = MaterialTheme.typography.labelSmall, color = bFg,
                            modifier = Modifier.clip(RoundedCornerShape(50)).background(bBg).padding(horizontal = 8.dp, vertical = 2.dp))
                    }
                    Text("›", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
