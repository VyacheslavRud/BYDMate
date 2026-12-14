package com.bydmate.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bydmate.app.cluster.ClusterEntryPoint
import com.bydmate.app.hud.HudController
import com.bydmate.app.hud.HudRingProbe
import com.bydmate.app.hud.RingAnswer
import com.bydmate.app.hud.RingDirection
import com.bydmate.app.hud.RingShape
import com.bydmate.app.hud.RingStep
import com.bydmate.app.hud.ringParked
import com.bydmate.app.ui.components.AppAlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun HudRingProbeRow(entry: ClusterEntryPoint, connected: Boolean) {
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    SettingActionRow(
        title = "Проба колец",
        description = "На стоянке в P, при 0 км/ч. Включи HUD и заверши маршрут. На ответ даётся 20 секунд.",
        buttonLabel = "Начать",
        enabled = connected && !running,
        onClick = { result = ""; running = true },
    )
    if (result.isNotEmpty()) SettingHint(text = result)
    if (!running) return
    val owner = LocalLifecycleOwner.current
    val probe = remember {
        val hud = entry.hudController()
        HudRingProbe(
            bound = { hud.boundBridge?.takeIf { hud.status.value == HudController.Status.ON && hud.isEnabled() } },
            parked = { entry.helperClient().ringParked() },
        )
    }
    var step by remember { mutableStateOf<RingStep?>(null) }
    // Cancel directly from ON_STOP. A background activity may not recompose until it resumes.
    val session = rememberCoroutineScope()
    val stop = {
        session.cancel()
        running = false
    }
    DisposableEffect(owner, probe) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) stop()
        }
        owner.lifecycle.addObserver(observer)
        val job = session.launch {
            result = withContext(Dispatchers.IO) { probe.run { step = it } }
            running = false
        }
        onDispose {
            job.cancel()
            owner.lifecycle.removeObserver(observer)
        }
    }
    AppAlertDialog(
        onDismissRequest = stop,
        title = { Text(step?.marker ?: "Проверка условий") },
        text = {
            step?.let { current ->
                RingQuestion(current) {
                    step = null
                    if (!probe.answer(it)) stop()
                }
            }
        },
        confirmButton = { TextButton(onClick = stop) { Text("Остановить") } },
    )
}

@Composable
private fun RingQuestion(step: RingStep, answer: (RingAnswer) -> Unit) {
    var shape by remember(step) { mutableStateOf<RingShape?>(null) }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        val selected = shape
        if (selected == null) {
            Text("Найди на стекле «${step.marker}». Как выглядит значок рядом с этой надписью?")
            if (step == RingStep.CONTROL) {
                TextButton(onClick = { answer(RingAnswer(step, RingShape.ARROW, RingDirection.RIGHT)) }) {
                    Text("Вижу «${step.marker}» и обычную стрелку вправо")
                }
            } else {
                TextButton(onClick = { shape = RingShape.CIRCLE_CCW }) { Text("Кольцо против часовой стрелки") }
                TextButton(onClick = { shape = RingShape.CIRCLE_CW }) { Text("Кольцо по часовой стрелке") }
                TextButton(onClick = { shape = RingShape.ARROW }) { Text("Обычная стрелка или разворот") }
                TextButton(onClick = { answer(RingAnswer(step, RingShape.BLANK, RingDirection.UNKNOWN)) }) {
                    Text("Надпись есть, значка нет")
                }
                TextButton(onClick = { answer(RingAnswer(step, RingShape.OTHER, RingDirection.UNKNOWN)) }) {
                    Text("Надпись есть, другой значок")
                }
            }
        } else {
            Text("Куда направлена стрелка?")
            for ((direction, label) in directions) {
                TextButton(onClick = { answer(RingAnswer(step, selected, direction)) }) { Text(label) }
            }
        }
        TextButton(onClick = { answer(RingAnswer(step, RingShape.NO_MARKER, RingDirection.UNKNOWN)) }) {
            Text("Не могу подтвердить — остановить")
        }
    }
}

private val directions = listOf(
    RingDirection.LEFT to "Налево", RingDirection.STRAIGHT to "Прямо",
    RingDirection.RIGHT to "Направо", RingDirection.UTURN to "Разворот", RingDirection.UNKNOWN to "Не различаю",
)
