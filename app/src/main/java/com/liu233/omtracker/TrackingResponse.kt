package com.liu233.omtracker

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min

private const val CENTER_RADIUS = .009f

/** Hold the recording budget without compounding late callbacks or bursting. */
internal class EcoPacer {
    private var nextNs = 0L
    private var lastNs = 0L

    fun reset() {
        nextNs = 0L
        lastNs = 0L
    }

    fun due(nowNs: Long, moving: Boolean = false): Boolean {
        val period = 1_000_000_000L / if (moving) 30 else 22
        // Allow small camera-clock jitter at 30 Hz without spending two frames
        // waiting for a deadline that was only missed by a few microseconds.
        val tolerance = if (moving) 3_000_000L else 0L
        if (nextNs != 0L && (nowNs + tolerance < nextNs || nowNs - lastNs < 30_000_000L)) return false
        nextNs = if (nextNs == 0L || nowNs - nextNs >= period) nowNs + period else nextNs + period
        lastNs = nowNs
        return true
    }
}

/** Schedule on the camera clock. Carry fractional periods forward without queueing catch-up frames. */
internal class VotPacer {
    private var nextNs = 0L
    private var lastNs = 0L

    fun reset() {
        nextNs = 0L
        lastNs = 0L
    }

    fun due(nowNs: Long, fast: Boolean): Boolean {
        if (nextNs != 0L && (nowNs < nextNs || nowNs - lastNs < 14_000_000L)) return false
        val period = 1_000_000_000L / 45
        nextNs = when {
            !fast -> nowNs + 22_000_000L
            nextNs == 0L || nowNs - nextNs >= period -> nowNs + period
            else -> nextNs + period
        }
        lastNs = nowNs
        return true
    }
}

/** Mobile 7 uses the very first valid box to drive the motors. Check the selection
 * and bound the initial command independently of the user's speed setting and FPS. */
internal class VotStartGuard {
    private var anchorX = 0f
    private var anchorY = 0f
    private var toleranceX = 0f
    private var toleranceY = 0f
    private var anchored = false
    private var previousX = 0f
    private var previousY = 0f
    private var previousNs = 0L
    private var lastModelNs = 0L
    private var firstNs: Long? = null
    private var startedNs: Long? = null
    private var lastBriefLossNs: Long? = null
    private var confirmRecovery = false
    private var confirmedSteps = 0
    private var axis = 0
    private var skipped = false
    val active get() = startedNs != null
    var x = .5f
        private set
    var y = .5f
        private set

    enum class Action { SEND, WAIT, STOP, SKIP }
    enum class StopReason { AXIS, GAP, CONFIDENCE, BOUNDS, JUMP }
    var stopReason: StopReason? = null
        private set

    // A second, independent measurement can bridge a background change only
    // on a running lock. Weak frames cannot keep each other alive.
    fun canContinue(nowNs: Long): Boolean {
        val started = startedNs ?: return false
        return nowNs - started >= 150_000_000L && nowNs - previousNs in 1L..65_000_000L &&
            nowNs - lastModelNs in 1L..135_000_000L
    }

    fun update(
        nowNs: Long, rawX: Float, rawY: Float, score: Float, currentAxis: Int,
        commandX: Float, commandY: Float, confirmedMotion: Boolean = false, corroborated: Boolean = false
    ): Action {
        val wasActive = active
        val gap = nowNs - previousNs
        // One marginal frame on a well-established, nearby track does not prove loss.
        // Do not transmit it or advance the BLE watchdog. An actual loss, jump, axis
        // change, strong correction or second bad sample must still stop immediately.
        val since = startedNs
        val supported = corroborated && score in .24f..<.34f && canContinue(nowNs) &&
            currentAxis == axis && abs(rawX - previousX) < .045f && abs(rawY - previousY) < .045f
        if (!corroborated && since != null && !skipped && currentAxis == axis && gap in 1L..65_000_000L &&
            nowNs - since >= 150_000_000L && score >= .25f && score < .34f &&
            rawX in 0f..1f && rawY in 0f..1f &&
            abs(rawX - previousX) < .020f && abs(rawY - previousY) < .020f &&
            canSkipAxis(x, rawX) && canSkipAxis(y, rawY)) {
            skipped = true
            return Action.SKIP
        }
        skipped = false
        val limit = limit(nowNs, rawX, rawY, if (supported) .34f else score, currentAxis, confirmedMotion)
        val bound = if (supported) min(.035f, limit) else limit
        if (bound == 0f) return if (wasActive) Action.STOP else Action.WAIT
        if (!supported) lastModelNs = nowNs
        val dt = (gap * 1e-9f).coerceIn(.008f, .06f)
        x = shape(x, commandX, rawX, bound, dt, wasActive)
        y = shape(y, commandY, rawY, bound, dt, wasActive)
        return Action.SEND
    }

    // A weak observation near or across center must not prolong an old correction.
    private fun canSkipAxis(last: Float, raw: Float): Boolean {
        val offset = last - .5f
        val error = raw - .5f
        return offset == 0f || (abs(offset) < .08f && abs(error) > CENTER_RADIUS && offset * error > 0f)
    }

    // Shape the final transmitted offset, including the startup limit. Build up
    // smoothly but let braking take effect sooner than extra acceleration.
    private fun shape(last: Float, request: Float, raw: Float, bound: Float, dt: Float, running: Boolean): Float {
        val desired = (request - .5f).coerceIn(-bound, bound)
        val previous = last - .5f
        if (!desired.isFinite() || desired * (raw - .5f) < 0f || previous * desired < 0f) return .5f
        if (desired == 0f && (abs(raw - .5f) <= CENTER_RADIUS || previous * (raw - .5f) <= 0f)) return .5f
        if (!running) return .5f + desired
        val braking = abs(desired) < abs(previous)
        val tau = if (braking) .024f else .036f
        val blend = 1f - exp(-dt / tau)
        val change = (desired - previous) * blend
        val maxRate = if (braking) .66f else .48f + 2.5f * abs(raw - .5f)
        val step = dt * maxRate
        val next = previous + change.coerceIn(-step, step)
        val ceiling = min(bound, abs(desired) + min(.023f, abs(raw - .5f)))
        return .5f + next.coerceIn(-ceiling, ceiling)
    }

    fun select(x: Float, y: Float, width: Float, height: Float) {
        restart()
        anchored = true
        anchorX = x
        anchorY = y
        toleranceX = (width * .55f).coerceIn(.06f, .14f)
        toleranceY = (height * .55f).coerceIn(.06f, .14f)
    }

    fun restart() {
        lastBriefLossNs = null
        confirmRecovery = false
        clearLock(null)
    }

    private fun clearLock(reason: StopReason?) {
        stopReason = reason
        firstNs = null
        startedNs = null
        confirmedSteps = 0
        skipped = false
        x = .5f
        y = .5f
    }

    /** Zero means withhold the box, including when the previous command needs a stop. */
    fun limit(nowNs: Long, x: Float, y: Float, score: Float, currentAxis: Int, confirmedMotion: Boolean = false): Float {
        if (firstNs != null && (axis != currentAxis || nowNs - previousNs !in 1L..120_000_000L)) {
            clearLock(if (axis != currentAxis) StopReason.AXIS else StopReason.GAP)
        }
        if (score !in .34f..1f) {
            // Two short locks in a row can pulse the motors on an ambiguous target.
            // Require a stable run before rearming, never postpone the stop itself.
            startedNs?.let { start ->
                if (nowNs - start < 350_000_000L) {
                    confirmRecovery = lastBriefLossNs?.let { nowNs - it in 1L..1_500_000_000L } == true
                    lastBriefLossNs = nowNs
                } else lastBriefLossNs = null
            }
            clearLock(StopReason.CONFIDENCE)
            return 0f
        }
        if (x !in 0f..1f || y !in 0f..1f ||
            anchored && (abs(x - anchorX) > toleranceX || abs(y - anchorY) > toleranceY)) {
            clearLock(StopReason.BOUNDS)
            return 0f
        }
        val first = firstNs
        val starting = startedNs?.let { nowNs - it < 620_000_000L } ?: true
        // A delayed preview can advance two frames at once. Only accept that larger
        // step after a steady start and agreement with the original selection.
        confirmedSteps = if (confirmedMotion && score >= .55f) min(3, confirmedSteps + 1) else 0
        val settled = startedNs?.let { nowNs - it } ?: 0L
        val jump = if (confirmedSteps > 0 && (settled >= 250_000_000L ||
                (confirmedSteps >= 3 && settled >= 150_000_000L))) .13f else .08f
        if (starting && first != null &&
            (abs(x - previousX) > jump || abs(y - previousY) > jump)) {
            // Do not treat a jump to the background as a fresh selection.
            if (active) select(previousX, previousY, .15f, .15f)
            clearLock(StopReason.JUMP)
            return 0f
        }
        previousNs = nowNs
        previousX = x
        previousY = y
        axis = currentAxis
        if (first == null) {
            firstNs = nowNs
            return 0f
        }
        val confirmationNs = if (confirmRecovery) 180_000_000L else 40_000_000L
        if (nowNs - first < confirmationNs) return 0f
        if (!active) {
            stopReason = null
            confirmRecovery = false
            startedNs = nowNs
            anchored = false
        }
        val t = (nowNs - checkNotNull(startedNs)) * 1e-9f
        return min(.48f, .025f + 1.2f * t * t)
    }
}

/** Per-axis response in normalized viewfinder coordinates. Display prediction never feeds the tracker. */
internal class TrackingResponse {
    private val controlFilter = OneEuroFilter(5f, 22f, 1.5f)
    private var lastTimeNs = 0L
    private var panVelocity = 0f
    private var panRate = 0f
    private var panTrend = 0f
    private var pendingPan = 0f
    private val video = VideoPanControl()
    private var panNoiseUntilNs = 0L
    private var previousReversal = false
    private var alignedFor = 0f
    private var fineTrim = 0f
    private val displayFilter = OneEuroFilter(4.5f, 18f, 1.5f)
    private var previous = Float.NaN
    private var previousDelta = 0f
    private var previousVelocity = 0f
    private var holdingCenter = true
    var display = 0.5f
        private set
    var command = 0.5f
        private set

    fun reset() {
        controlFilter.reset()
        lastTimeNs = 0L
        panVelocity = 0f
        panRate = 0f
        panTrend = 0f
        pendingPan = 0f
        video.reset()
        panNoiseUntilNs = 0L
        previousReversal = false
        alignedFor = 0f
        fineTrim = 0f
        displayFilter.reset()
        previous = Float.NaN
        previousDelta = 0f
        previousVelocity = 0f
        holdingCenter = true
    }

    fun update(
        position: Float, velocity: Float, timeNs: Long, inferenceNs: Long,
        score: Float, goodFrames: Int, scene: Int, speed: Int, pan: Boolean = false,
        center: Boolean = false, yawRate: Float = Float.NaN, stabilizedVideo: Boolean = false,
        zoom: Float = 1f
    ) {
        val fast = scene == 2 && speed == 2
        val smoothPan = fast && pan
        val observed = velocity.coerceIn(-1.5f, 1.5f)
        val elapsed = timeNs - lastTimeNs
        val dt = (elapsed * 1e-9f).coerceIn(.008f, .10f)
        lastTimeNs = timeNs
        // The camera may already be panning before the delayed preview shows it.
        // Only the image can initiate or reverse a command.
        if (smoothPan && yawRate.isFinite()) {
            panRate += (abs(yawRate).coerceAtMost(30f) - panRate) * (1f - exp(-dt / .05f))
            // A stabilized preview can keep drifting well after the phone slows.
            // Estimate the portion of the pan still absent from the preview.
            val pending = (yawRate / 70f * .48f).coerceIn(-.06f, .06f)
            pendingPan += (pending - pendingPan) * (1f - exp(-dt / .48f))
        } else {
            panRate = 0f
            pendingPan = 0f
        }
        val videoPan = smoothPan && center && stabilizedVideo
        if (!videoPan) video.reset()
        val delta = position - previous
        // At recording cadence, alternating sub-percent localization errors can
        // produce a new pan speed on every frame. Preserve sustained motion.
        val reversingNoise = smoothPan && dt >= .04f && delta * previousDelta < 0f &&
            abs(delta) < .008f && abs(previousDelta) < .008f
        if (reversingNoise && previousReversal && min(abs(delta), abs(previousDelta)) >= .002f) {
            panNoiseUntilNs = timeNs + 120_000_000L
        }
        previousReversal = reversingNoise
        val steadyPan = smoothPan && timeNs < panNoiseUntilNs && abs(delta) < .006f &&
            abs(delta + previousDelta) < .009f
        // A time-based average keeps the same velocity window in recording and preview.
        val v = if (smoothPan) {
            val sample = if (reversingNoise) (observed + previousVelocity) * .5f else observed
            panVelocity += (sample - panVelocity) * (1f - exp(-dt / .060f))
            panVelocity
        } else if (fast) (observed + previousVelocity) * .5f else observed
        previousVelocity = observed
        if (smoothPan) panTrend += (v - panTrend) * (1f - exp(-dt / .065f))
        else panTrend = 0f
        val trend = delta + previousDelta
        previousDelta = if (delta.isFinite()) delta else 0f
        previous = position
        val consistent = delta * v > 0f && observed * v > 0f
        val moving = fast && !steadyPan && score >= .55f && abs(v) > .05f && consistent
        // A small one-frame wobble during a sustained approach may still brake.
        // Never add outward lead or move the display on this weaker evidence.
        val approaching = fast && v * (position - .5f) < 0f &&
            (smoothPan || consistent || (trend * v > 0f && abs(delta) < .004f))
        val control = controlFilter.filter(if (reversingNoise) position - delta * .5f else position, timeNs)
        val filtered = displayFilter.filter(position, timeNs)
        // Require current motion in the same direction as the velocity estimate. Do not
        // extrapolate a stale estimate when the target stops, reverses or loses confidence.
        val lagSec = (inferenceNs * 1e-9f).coerceIn(0f, 0.025f)
        val displayLead = if (moving) (v * (lagSec + 0.008f)).coerceIn(-0.025f, 0.025f) else 0f
        display = (filtered + displayLead).coerceIn(0f, 1f)

        // Separate entry and release radii. Tiny changes in measured velocity must
        // not turn a centered target into alternating motor commands.
        val rawError = position - .5f
        val measured = control - .5f
        // Tighten framing only for sustained errors on one side of center. A single
        // noisy box or a sign change must not re-arm a resting motor.
        val sameSide = rawError * measured > 0f && (rawError - delta) * rawError > 0f
        alignedFor = when {
            !center || !fast || !sameSide || abs(rawError) <= .0035f || score < .34f -> 0f
            score < .45f -> (alignedFor - dt).coerceAtLeast(0f)
            else -> min(.25f, alignedFor + dt)
        }
        val precision = ((alignedFor - .06f) / .12f).coerceIn(0f, 1f)
        val stopRadius = CENTER_RADIUS - .0055f * precision
        val livePan = smoothPan && center && yawRate.isFinite()
        if (videoPan) {
            video.observe(dt, elapsed, yawRate, zoom, rawError, .6f * panTrend + .4f * v,
                consistent = sameSide && !steadyPan && score >= .55f)
        }
        val outward = livePan && !steadyPan && panTrend * measured > 0f && score >= .55f
        val driftStrength = if (outward) ((abs(panTrend) - .006f) / .010f).coerceIn(0f, 1f) else 0f
        val earlyStart = driftStrength * precision * (if (stabilizedVideo) .0034f else .0025f)
        if (fast) {
            if (abs(rawError) <= stopRadius || measured * rawError <= 0f) holdingCenter = true
            else if (abs(rawError) >= .017f - .009f * precision - earlyStart &&
                abs(measured) >= .012f - .005f * precision - earlyStart) holdingCenter = false
            if (holdingCenter) {
                fineTrim = 0f
                previousReversal = false
                panNoiseUntilNs = 0L
                command = .5f
                return
            }
        }
        val deadzone = when {
            smoothPan -> stopRadius
            fast -> .006f - .0025f * precision
            scene == 0 -> 0.030f
            scene == 2 -> 0.006f
            scene == 3 -> 0.015f
            else -> 0.020f
        }
        val rampFrames = when {
            fast -> 2
            scene == 0 -> 35
            scene == 2 -> 4
            scene == 3 -> 15
            else -> 20
        }
        val rampMin = if (fast) 0.65f else if (scene == 2) 0.35f else 0.18f
        val ramp = (goodFrames.toFloat() / rampFrames).coerceIn(rampMin, 1f)
        val leadSec = when {
            scene == 0 -> 0f
            smoothPan -> {
                val confidence = ((score - .55f) / .15f).coerceIn(0f, 1f)
                val motion = if (steadyPan) 0f else (abs(v) / .04f).coerceAtMost(1f)
                val rapid = ((abs(v) - .05f) / .06f).coerceIn(0f, 1f)
                val horizon = when {
                    measured * v < 0f -> .13f + lagSec + .045f * precision * rapid
                    consistent && trend * v > 0f -> .075f + lagSec
                    else -> 0f
                }
                horizon * motion * confidence
            }
            fast -> if (moving || approaching) {
                val confidence = ((score - .55f) / .15f).coerceIn(0f, 1f)
                if (measured * v < 0f) {
                    (.120f + lagSec) * confidence * ((abs(v) - .030f) / .065f).coerceIn(0f, 1f)
                } else {
                    (.024f + lagSec) * confidence * ((abs(v) - .05f) / .15f).coerceIn(0f, 1f)
                }
            } else 0f
            abs(v) <= .05f -> 0f
            speed == 2 -> 0.042f
            speed == 1 -> 0.024f
            else -> 0.012f
        }
        // On approach, allow prediction to brake, never to drive past the center.
        val maxLead = when {
            !fast -> .06f
            measured * v < 0f -> min(.065f, abs(measured) * .8f)
            else -> min(.06f, abs(measured) * .45f)
        }
        val brake = if (smoothPan && approaching && measured * v < 0f && v * panTrend > 0f && !steadyPan) {
            // At a typical 70° field of view, compensate for up to 100 ms of
            // camera motion. Fade out with weak or near-stationary observations.
            val closing = ((abs(panTrend) - .016f) / .04f).coerceIn(0f, 1f)
            val nearCenter = ((.035f - abs(measured)) / .019f).coerceIn(0f, 1f)
            val distance = min(.006f, (panRate - .6f).coerceAtLeast(0f) / 700f) * closing * nearCenter
            if (measured > 0f) -distance else distance
        } else 0f
        // Slow movement across center can take a large part of a second to clear
        // the motor's response threshold. Use the sustained drift, not a single
        // noisy velocity sample, to start a small correction sooner.
        val drift = if (smoothPan && !steadyPan && panTrend * v > 0f && measured * v > 0f) {
            val confidence = ((score - .55f) / .15f).coerceIn(0f, 1f)
            val lowSpeed = ((.06f - abs(panTrend)) / .025f).coerceIn(0f, 1f)
            val movement = panTrend - panTrend.coerceIn(-.013f, .013f)
            val nearCenter = ((.028f - abs(measured)) / .012f).coerceIn(0f, 1f)
            (movement * .30f).coerceIn(-.005f, .005f) * confidence * lowSpeed * nearCenter * precision
        } else 0f
        val lead = (v * leadSec + brake + drift).coerceIn(-maxLead, maxLead)
        val returning = if (smoothPan) approaching && abs(v) > .055f else measured * delta < 0f || approaching
        val offset = if (fast && returning) {
            // A fast return towards center can leave the filter trailing the target.
            (measured + lead).coerceIn(-abs(rawError), abs(rawError))
        } else measured + lead
        val error = when {
            offset > deadzone -> offset - deadzone
            offset < -deadzone -> offset + deadzone
            else -> 0f
        }
        val gain = when {
            smoothPan -> 1.48f
            fast -> 1.05f + 0.60f * (abs(measured) / .05f).coerceIn(0f, 1f)
            speed == 2 -> 1.45f
            speed == 1 -> 1.05f
            else -> 0.80f
        }
        val boost = if (speed == 2) 1f + 0.35f * min(0.5f, abs(error)) else 1f
        // The firmware ignores very small offsets. Take up that threshold earlier
        // on a steady drift, fading the extra demand as the phone starts turning.
        val base = error * gain * boost
        if (livePan && precision == 1f && score >= .55f && abs(rawError) in .005f.. .022f &&
            panRate < .8f && error * rawError > 0f && !steadyPan && abs(panTrend) < .05f) {
            val speed = (1f - panRate / .8f).coerceIn(0f, 1f)
            val room = (.019f - abs(base)).coerceIn(0f, .012f)
            val target = (if (error > 0f) room else -room) * speed
            val tau = if (abs(target) < abs(fineTrim)) .045f else .38f - .30f * driftStrength
            fineTrim += (target - fineTrim) * (1f - exp(-dt / tau))
        } else fineTrim = 0f
        var demand = base + fineTrim
        if (livePan && stabilizedVideo && precision > 0f && abs(measured) < .042f && score > .55f) {
            val side = if (measured > 0f) 1f else -1f
            val closing = (pendingPan * side).coerceAtLeast(0f)
            val strength = ((.042f - abs(measured)) / .014f).coerceIn(0f, 1f) *
                ((score - .55f) / .15f).coerceIn(0f, 1f) * precision
            // Approximate the damped preview by a first-order lag. Its derivative
            // leads the visible offset, but may only drive towards the current target.
            val trendLead = if (steadyPan) 0f else (.56f * panTrend * side).coerceIn(-.035f, .016f)
            val remaining = (abs(measured) - stopRadius + trendLead - .25f * closing).coerceAtLeast(0f)
            val threshold = .011f * (remaining / .004f).coerceAtMost(1f)
            val request = (.72f * remaining + threshold).coerceAtMost(.032f)
            val moving = maxOf(driftStrength, (closing / .008f).coerceAtMost(1f),
                (-panTrend * side / .014f).coerceIn(0f, 1f))
            val limited = if (outward) request else minOf(abs(demand), request)
            demand += (side * limited - demand) * (strength * moving)
        }
        if (videoPan) {
            val approachingSpeed = if (observed * rawError < 0 && v * observed > 0 && !steadyPan)
                min(abs(observed), abs(v)) else 0f
            demand = video.command(demand, rawError, approachingSpeed, dt, inferenceNs, score, zoom, livePan)
        }
        val requested = demand * ramp
        val output = when {
            !smoothPan -> requested
            !delta.isFinite() -> requested.coerceIn(-.012f, .012f)
            else -> {
                // Bound lag on large changes. As the request tends to zero, the
                // allowed residual shrinks too, so braking cannot preserve a pan.
                val margin = min(.032f, abs(requested) * .75f)
                val residual = (command - .5f - requested).coerceIn(-margin, margin)
                // Dampen only small corrections during repeated reversals. A stop has
                // zero margin above and larger corrections retain the normal response.
                val damping = if (steadyPan && abs(residual) < .010f) .78f else min(.5f, exp(-dt / .055f))
                requested + residual * damping
            }
        }
        command = (.5f + output).coerceIn(.02f, .98f)
    }
}
