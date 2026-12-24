package com.arin.player.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** A time as typed: hours, minutes and seconds, each in its own box. An empty box counts as 0. */
data class TypedTime(val h: String, val m: String, val s: String) {
    val ms: Long
        get() = (h.toLongOrNull() ?: 0) * 3_600_000 + (m.toLongOrNull() ?: 0) * 60_000 +
            Math.round((s.replace(',', '.').toDoubleOrNull() ?: 0.0) * 1000)

    companion object {
        private val WHOLE = Regex("\\d{0,3}")
        private val SECONDS = Regex("\\d{0,3}([.,]\\d?)?")

        fun isWhole(t: String) = WHOLE.matches(t)
        fun isSeconds(t: String) = SECONDS.matches(t)

        /** Without an hours box the minutes go on past 59. */
        fun of(ms: Long, hours: Boolean): TypedTime {
            val min = ms / 60_000
            return TypedTime(
                if (hours) "${min / 60}" else "",
                if (hours) String.format(Locale.US, "%02d", min % 60) else "$min",
                String.format(Locale.US, "%02d.%d", ms / 1000 % 60, ms % 1000 / 100),
            )
        }
    }
}

/** What is wrong with a part, in words for the user, or null when it is fine. */
fun rangeProblem(from: Long, to: Long, lenMs: Long): String? = when {
    lenMs > 0 && from >= lenMs -> "The start is after the end of the video (${fmt(lenMs)})"
    lenMs > 0 && to > lenMs + 999 -> "The video is only ${fmt(lenMs)} long"
    to - from < 500 -> "The end must be later than the start"
    else -> null
}

/** Boxes to type a time in. [label] is "Start" or "End". */
@Composable
fun TimeInput(label: String, ms: Long, hours: Boolean, last: Boolean, onChange: (Long) -> Unit, modifier: Modifier = Modifier) {
    var typed by remember { mutableStateOf(TypedTime.of(ms, hours)) }
    var known by remember { mutableStateOf(ms) }
    if (ms != known) {
        // changed by one of the buttons, not by typing
        known = ms
        typed = TypedTime.of(ms, hours)
    }
    fun type(t: TypedTime) {
        typed = t
        known = t.ms
        onChange(t.ms)
    }
    Row(modifier, verticalAlignment = Alignment.Top) {
        if (hours) {
            Box(typed.h, "$label hours", "h", 32.dp, false, TypedTime::isWhole) { type(typed.copy(h = it)) }
            Colon()
        }
        Box(typed.m, "$label minutes", "min", 38.dp, false, TypedTime::isWhole) { type(typed.copy(m = it)) }
        Colon()
        Box(typed.s, "$label seconds", "sec", 48.dp, last, TypedTime::isSeconds) { type(typed.copy(s = it)) }
    }
}

@Composable
private fun Colon() = Text(":", Modifier.padding(horizontal = 2.dp, vertical = 6.dp), fontSize = 15.sp)

@Composable
private fun Box(
    text: String, description: String, unit: String, width: Dp, last: Boolean, allowed: (String) -> Boolean, onText: (String) -> Unit,
) {
    var field by remember { mutableStateOf(TextFieldValue(text)) }
    var focused by remember { mutableStateOf(false) }
    if (field.text != text) field = TextFieldValue(text, TextRange(text.length))
    // the first digit typed replaces what was there
    LaunchedEffect(focused) { if (focused) field = field.copy(selection = TextRange(0, field.text.length)) }
    val colors = MaterialTheme.colorScheme
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        BasicTextField(
            value = field,
            onValueChange = {
                if (allowed(it.text)) {
                    val changed = it.text != field.text
                    field = it
                    if (changed) onText(it.text)
                }
            },
            modifier = Modifier.width(width).onFocusChanged { focused = it.isFocused }
                .semantics { contentDescription = description }
                .border(if (focused) 2.dp else 1.dp, if (focused) colors.primary else colors.outline, RoundedCornerShape(8.dp))
                .padding(vertical = 7.dp),
            textStyle = TextStyle(color = colors.onSurface, fontSize = 15.sp, textAlign = TextAlign.Center),
            singleLine = true,
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(
                keyboardType = if (unit == "sec") KeyboardType.Decimal else KeyboardType.Number,
                imeAction = if (last) ImeAction.Done else ImeAction.Next,
            ),
        )
        Text(unit, fontSize = 10.sp, color = colors.onSurface.copy(alpha = 0.6f))
    }
}
