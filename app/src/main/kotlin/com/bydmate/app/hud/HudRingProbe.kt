package com.bydmate.app.hud

import android.os.Build
import android.util.Log
import com.bydmate.app.BuildConfig
import com.bydmate.app.data.autoservice.SentinelDecoder
import com.bydmate.app.data.nativestack.FidAddresses
import com.bydmate.app.data.vehicle.BatchReadItem
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.navdata.NavGuidanceHub
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

internal val hudProbeLock = Mutex()

/** Candidate raw glyphs, not Gaode maneuvers or exit indices. No changes to the route mapping. */
internal enum class RingStep(val f28: Int) {
    CONTROL(2),
    CCW_LEFT(15), CCW_STRAIGHT(20), CCW_RIGHT(18), CCW_UTURN(22),
    CW_LEFT(16), CW_STRAIGHT(19), CW_RIGHT(17), CW_UTURN(21);

    val marker get() = "Проба R$f28"
}

internal enum class RingShape { ARROW, CIRCLE_CW, CIRCLE_CCW, BLANK, OTHER, NO_MARKER }
internal enum class RingDirection { LEFT, STRAIGHT, RIGHT, UTURN, UNKNOWN }
internal data class RingAnswer(val step: RingStep, val shape: RingShape, val direction: RingDirection) {
    fun verified() = shape != RingShape.NO_MARKER && (step != RingStep.CONTROL ||
        (shape == RingShape.ARROW && direction == RingDirection.RIGHT))
}

internal suspend fun HelperClient.ringParked(): Boolean {
    val speed = FidAddresses.of("speed")
    val gear = FidAddresses.of("gear")
    val pair = readBatch(listOf(BatchReadItem(7, speed.device, speed.fid), BatchReadItem(5, gear.device, gear.fid)))
    return ringParked(pair)
}

internal fun ringParked(values: List<Pair<Int, Int>>?): Boolean {
    if (values?.size != 2 || values.any { it.first != 0 }) return false
    return values[1].second == 1 && SentinelDecoder.parseFloatFromShellInt(values[0].second) == 0f
}

/** One foreground dialog owns one session. No service starts, arming, CAN, or preferences. */
internal class HudRingProbe(
    private val bound: () -> HudEventSink?,
    private val parked: suspend () -> Boolean,
    private val guidance: () -> Boolean = { NavGuidanceHub.snapshot().active },
) {
    private val answers = Channel<RingAnswer>(1)
    private var sent = false
    private var lastRc: Int? = null

    fun answer(value: RingAnswer) = answers.trySend(value).isSuccess

    suspend fun run(show: (RingStep) -> Unit): String {
        if (BuildConfig.BUILD_TYPE != "dev") return "Только для Dev"
        if (!hudProbeLock.tryLock()) return "Другая проверка HUD уже запущена"
        return try {
            val sink = bound() ?: return "Включи проекцию и дождись подключения HUD"
            runCatching { session(sink, show) }.getOrElse { e ->
                if (e is CancellationException) {
                    log("cancelled")
                    throw e
                }
                log("error ${e.javaClass.simpleName}")
                "Проверка прервана"
            }
        } finally {
            answers.close()
            hudProbeLock.unlock()
        }
    }

    private suspend fun session(sink: HudEventSink, show: (RingStep) -> Unit): String {
        log("start firmware=${Build.DISPLAY}")
        try {
            for (step in RingStep.values()) {
                val answer = withTimeoutOrNull(20_000L) { observe(sink, step, show) }
                    ?: return stop("Время истекло, результат не подтверждён")
                log("step=$step f28=${step.f28} shape=${answer.shape} direction=${answer.direction} verified=${answer.verified()}")
                if (!answer.verified()) return stop("Метка или контрольная стрелка не подтверждена")
            }
            return "Проверка завершена. Наблюдения записаны в журнал HUD."
        } catch (e: Interrupted) {
            return stop(e.reason)
        } finally {
            if (sent) clear(sink)
        }
    }

    private suspend fun checkParked() {
        if (guidance()) throw Interrupted("Запущена навигация")
        if (withTimeoutOrNull(1_500L) { parked() } != true) throw Interrupted("Нужно подтверждение P и скорости 0 км/ч")
    }

    private suspend fun observe(sink: HudEventSink, step: RingStep, show: (RingStep) -> Unit): RingAnswer {
        val frame = HudProtobufBuilder.ringTestFrame(step)
        var first = true
        while (true) {
            checkParked()
            val job = currentCoroutineContext()
            val rc = synchronized(sink) {
                job.ensureActive()
                if (bound() !== sink || guidance()) throw Interrupted("Изменился режим HUD или запущена навигация")
                sink.fireEvent(HudSomeIpBridge.TOPIC_NAVI, frame)
            }
            if (first || rc != lastRc) log("step=$step f28=${step.f28} rc=$rc")
            lastRc = rc
            if (rc != 0) throw Interrupted("Шлюз отклонил кадр R${step.f28} (rc=$rc)")
            sent = true
            if (first) show(step)
            first = false
            val answer = withTimeoutOrNull(HudPushLoop.PERIOD_MS) { answers.receive() }
            if (answer?.step == step) return answer
        }
    }

    /** Serialize with the live loop, including its initial snapshot. Never clear a live route. */
    private fun clear(sink: HudEventSink) {
        val rc = synchronized(sink) {
            if (bound() !== sink || guidance()) return@synchronized "handover"
            runCatching { sink.fireEvent(HudSomeIpBridge.TOPIC_NAVI, HudProtobufBuilder.buildClearFrame(0)) }
                .getOrNull()?.toString() ?: "failed"
        }
        log("clear=$rc")
    }

    private class Interrupted(val reason: String) : Exception(reason)
    private fun stop(reason: String): String = reason.also { log("stopped $it") }
    private fun log(message: String) {
        Log.i("HudCheck", "ring $message")
        Trace.event(TraceArea.HUD, "ring-probe", "result" to message)
    }
}
