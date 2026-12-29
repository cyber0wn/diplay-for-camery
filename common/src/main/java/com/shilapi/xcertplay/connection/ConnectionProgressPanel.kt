package com.shilapi.xcertplay.connection

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.shilapi.xcertplay.DiPlayPalette
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.progress.ConnectionChannel
import com.shilapi.xcertplay.orchestration.progress.ConnectionOutcome
import com.shilapi.xcertplay.orchestration.progress.ConnectionProgress
import com.shilapi.xcertplay.orchestration.progress.ConnectionProgressSnapshot
import com.shilapi.xcertplay.orchestration.progress.ConnectionStep
import com.shilapi.xcertplay.orchestration.progress.ConnectionTask
import com.shilapi.xcertplay.orchestration.progress.ConnectionTaskState
import java.text.NumberFormat
import kotlin.math.ceil

/** Self-contained waiting-screen widget. Transport events go to the model, never this view. */
internal class ConnectionProgressPanel(context: Context) : LinearLayout(context) {
    internal data class HaloSnapshot(
        val progressFraction: Float,
        val elapsedMillis: Long,
        val remainingMillis: Long?,
        val attempt: Int,
        val connected: Boolean,
        val failed: Boolean,
        val btComplete: Boolean,
        val hotspotComplete: Boolean,
    )

    var onHaloSnapshot: ((HaloSnapshot) -> Unit)? = null

    private val history = ConnectionProgressHistory(context)
    private var model: ConnectionProgress? = null
    private var pendingWireless = false
    private var pendingChannel = ConnectionChannel.FRAMEWORK
    private val displayedChannel get() = model?.channel ?: pendingChannel
    private var isNight = true
    private var palette = DiPlayPalette.DARK
    private var cockpit = CamryCockpitColors.DARK

    private val summary = text(14f, true).apply { gravity = Gravity.CENTER }
    private val nodes = LinearLayout(context).apply { orientation = VERTICAL }
    private val estimate = text(12f).apply { gravity = Gravity.CENTER }

    // Legacy grid cell references (for non-PIONEER_WIRELESS channels)
    private data class Cell(val label: TextView, val time: TextView, val hint: TextView)
    private val cells = mutableListOf<Cell>()

    // Camry Ice-Blue Cockpit dual parallel card references
    private data class DualCardViews(
        val root: LinearLayout,
        val iconBox: LinearLayout,
        val iconView: ImageView,
        val label: TextView,
        val badge: TextView,
        val hint: TextView,
        val time: TextView,
        val bar: CockpitBarView,
    )
    private var hotspotCard: DualCardViews? = null
    private var bluetoothCard: DualCardViews? = null

    // 7-node connected horizontal stepper references
    private data class StepperViews(
        val card: LinearLayout,
        val track: StepperTrackView,
        val labels: List<TextView>,
        val times: List<TextView>,
    )
    private var stepper: StepperViews? = null

    private var layoutKey: Pair<Int, List<ConnectionStep>>? = null
    private var tickerPosted = false
    private var initialized = false
    private val tick = object : Runnable {
        override fun run() {
            tickerPosted = false
            if (!isShown || !isAttachedToWindow) return
            render()
            if (model?.snapshot()?.outcome in listOf(ConnectionOutcome.CONNECTING, ConnectionOutcome.RETRYING)) schedule()
        }
    }

    init {
        orientation = VERTICAL
        setPadding(dp(8), dp(4), dp(8), dp(4))
        addView(summary, LayoutParams(-1, -2))
        addView(nodes, LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(6) })
        addView(estimate, LayoutParams(-1, -2))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setNight(true)
        render()
        initialized = true
    }

    /** Select the waiting layout before a controller exists, without starting attempt timing. */
    fun pendingTransport(wireless: Boolean, vehicleWireless: Boolean) {
        pendingWireless = wireless
        pendingChannel = when {
            wireless && vehicleWireless -> ConnectionChannel.PIONEER_WIRELESS
            wireless -> ConnectionChannel.WIRELESS
            else -> ConnectionChannel.FRAMEWORK
        }
        render()
    }

    fun begin(config: CarPlayRuntimeConfig): ConnectionProgress = history.create(config, model).also(::bind)

    fun bind(progress: ConnectionProgress?) {
        model = progress
        render()
        schedule()
    }

    fun retrying() { model?.stop(ConnectionOutcome.RETRYING); render(); schedule() }
    fun failed() { model?.stop(ConnectionOutcome.FAILED); render() }
    fun cancelled() { model?.stop(ConnectionOutcome.CANCELLED); render() }

    fun setNight(night: Boolean) {
        isNight = night
        palette = DiPlayPalette.of(night)
        cockpit = CamryCockpitColors.of(night)
        background = if (displayedChannel == ConnectionChannel.PIONEER_WIRELESS) {
            null
        } else {
            CamryCockpitDrawables.beveledCard(resources.displayMetrics.density, cockpit, radiusDp = 16f)
        }
        render()
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); schedule() }
    override fun onDetachedFromWindow() { removeCallbacks(tick); tickerPosted = false; super.onDetachedFromWindow() }
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (!initialized) return
        if (visibility == VISIBLE) schedule() else { removeCallbacks(tick); tickerPosted = false }
    }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (!initialized) return
        if (visibility == VISIBLE) schedule() else { removeCallbacks(tick); tickerPosted = false }
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (initialized && w != oldw) render()
    }

    private fun schedule() {
        if (!tickerPosted && isAttachedToWindow && isShown) { tickerPosted = true; postDelayed(tick, 500) }
    }

    private fun render() {
        val state = model?.snapshot()
        val steps = state?.steps ?: ConnectionProgress.stepsFor(pendingWireless, pendingChannel)
        val pioneerWireless = displayedChannel == ConnectionChannel.PIONEER_WIRELESS
        val density = resources.displayMetrics.density

        if (pioneerWireless) {
            background = null
            val stacked = width in 1 until dp(420)
            val key = (if (stacked) -1 else -2) to steps
            if (layoutKey != key) {
                layoutKey = key
                cells.clear()
                nodes.removeAllViews()
                buildCockpitWirelessLayout(stacked)
            }
            renderCockpitWireless(state, steps)
        } else {
            background = CamryCockpitDrawables.beveledCard(density, cockpit, radiusDp = 16f)
            val columns = if (width >= dp(560)) 6 else 3
            val key = columns to steps
            if (layoutKey != key) {
                layoutKey = key
                hotspotCard = null
                bluetoothCard = null
                stepper = null
                cells.clear()
                nodes.removeAllViews()
                buildGenericGrid(columns, steps)
            }
            renderGenericGrid(state, steps)
        }
    }

    private fun buildCockpitWirelessLayout(stacked: Boolean) {
        val pairRow = LinearLayout(context).apply {
            orientation = if (stacked) VERTICAL else HORIZONTAL
        }
        val hs = createDualCard(CockpitVectorIcons.Kind.WIFI)
        val bt = createDualCard(CockpitVectorIcons.Kind.BLUETOOTH)
        hotspotCard = hs
        bluetoothCard = bt
        if (stacked) {
            pairRow.addView(hs.root, LayoutParams(-1, -2))
            pairRow.addView(bt.root, LayoutParams(-1, -2).apply { topMargin = dp(10) })
        } else {
            pairRow.addView(hs.root, LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
            pairRow.addView(bt.root, LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        }
        nodes.addView(pairRow, LayoutParams(-1, -2))

        // 7-node connected horizontal stepper card
        val stepperCard = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(9))
        }
        val track = StepperTrackView(context)
        stepperCard.addView(track, LayoutParams(-1, dp(18)))

        val labelRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        val timeRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        val labels = mutableListOf<TextView>()
        val times = mutableListOf<TextView>()
        val shortIds = listOf(
            R.string.cockpit_step_prep,
            R.string.cockpit_step_parallel,
            R.string.cockpit_step_auth,
            R.string.cockpit_step_bootstrap,
            R.string.cockpit_step_join,
            R.string.cockpit_step_session,
            R.string.cockpit_step_video,
        )
        shortIds.forEach { resId ->
            val lbl = text(11f, true).apply {
                text = context.getString(resId)
                gravity = Gravity.CENTER
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
            val tm = text(10.5f).apply {
                gravity = Gravity.CENTER
                setSingleLine(true)
                fontFeatureSettings = "tnum"
            }
            labelRow.addView(lbl, LayoutParams(0, -2, 1f))
            timeRow.addView(tm, LayoutParams(0, -2, 1f))
            labels += lbl
            times += tm
        }
        stepperCard.addView(labelRow, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        stepperCard.addView(timeRow, LayoutParams(-1, -2).apply { topMargin = dp(1) })
        nodes.addView(stepperCard, LayoutParams(-1, -2).apply { topMargin = dp(10) })
        stepper = StepperViews(stepperCard, track, labels, times)
    }

    private fun createDualCard(iconKind: CockpitVectorIcons.Kind): DualCardViews {
        val root = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
        }
        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(CockpitVectorIcons.drawable(iconKind, cockpit.accent))
        }
        val iconBox = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            addView(iconView, LayoutParams(dp(18), dp(18)))
        }
        topRow.addView(iconBox, LayoutParams(dp(34), dp(34)))

        val textCol = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        val titleRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = text(13f, true).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        val badge = text(10f, true).apply {
            setSingleLine(true)
            setPadding(dp(6), dp(1), dp(6), dp(1))
        }
        titleRow.addView(label, LayoutParams(-2, -2))
        titleRow.addView(badge, LayoutParams(-2, -2).apply { marginStart = dp(6) })

        val hint = text(11f).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(titleRow, LayoutParams(-1, -2))
        textCol.addView(hint, LayoutParams(-1, -2).apply { topMargin = dp(1) })
        topRow.addView(textCol, LayoutParams(0, -2, 1f).apply { marginStart = dp(10); marginEnd = dp(8) })

        val time = text(18f, true).apply {
            gravity = Gravity.END
            setSingleLine(true)
            fontFeatureSettings = "tnum"
        }
        topRow.addView(time, LayoutParams(-2, -2))

        val bar = CockpitBarView(context)
        root.addView(topRow, LayoutParams(-1, -2))
        root.addView(bar, LayoutParams(-1, dp(10)).apply { topMargin = dp(8) })
        return DualCardViews(root, iconBox, iconView, label, badge, hint, time, bar)
    }

    private fun renderCockpitWireless(state: ConnectionProgressSnapshot?, steps: List<ConnectionStep>) {
        renderSummaryAndEstimate(state)
        val density = resources.displayMetrics.density

        fun taskFor(step: ConnectionStep): com.shilapi.xcertplay.orchestration.progress.ConnectionTaskSnapshot? {
            val target = when (step) {
                ConnectionStep.NETWORK -> ConnectionTask.WIRELESS_NETWORK
                ConnectionStep.DEVICE -> ConnectionTask.WIRELESS_LINK
                else -> return null
            }
            return state?.tasks?.firstOrNull {
                it.task == target &&
                    it.state != ConnectionTaskState.PENDING &&
                    (it.observedStart || it.state == ConnectionTaskState.COMPLETE || it.elapsedMillis > 0L)
            }
        }

        fun updateDualCard(
            views: DualCardViews?,
            step: ConnectionStep,
            iconKind: CockpitVectorIcons.Kind,
            runningAccent: Int,
            runningSoft: Int,
            runningBadgeRes: Int,
            expectedMs: Long,
        ): Triple<Boolean, Boolean, Boolean> {
            val card = views ?: return Triple(false, false, false)
            val current = state != null && state.current == step && state.outcome != ConnectionOutcome.COMPLETE
            val visited = state != null && step in state.visited
            val parallelTask = taskFor(step)
            val taskRunning = parallelTask?.state in setOf(ConnectionTaskState.RUNNING, ConnectionTaskState.RETRYING)
            val taskComplete = parallelTask?.state == ConnectionTaskState.COMPLETE
            val taskFailed = parallelTask?.state == ConnectionTaskState.FAILED
            val active = (current && !taskComplete) ||
                (taskRunning && state?.outcome in setOf(ConnectionOutcome.CONNECTING, ConnectionOutcome.RETRYING))
            val failed = (current && state?.outcome == ConnectionOutcome.FAILED) ||
                (taskFailed && state?.outcome == ConnectionOutcome.FAILED)
            val finished = (taskComplete || (visited && !current)) && !active && !failed

            val color = when {
                failed -> cockpit.danger
                finished -> cockpit.success
                active -> runningAccent
                else -> cockpit.subtle
            }
            val soft = when {
                failed -> cockpit.dangerSoft
                finished -> cockpit.successSoft
                active -> runningSoft
                else -> cockpit.track
            }
            val border = when {
                failed -> cockpit.danger
                active -> ColorUtils.setAlphaComponent(runningAccent, 128)
                else -> cockpit.cardBorder
            }
            val topHi = when {
                failed -> cockpit.danger
                active -> runningAccent
                else -> cockpit.cardTopHighlight
            }

            card.root.background = CamryCockpitDrawables.beveledCard(density, cockpit, border, topHi, radiusDp = 16f)
            card.iconBox.background = CamryCockpitDrawables.iconBadge(density, soft, ColorUtils.setAlphaComponent(color, 72), radiusDp = 10f)
            card.iconView.setImageDrawable(
                CockpitVectorIcons.drawable(
                    when {
                        finished -> CockpitVectorIcons.Kind.CHECK
                        failed -> CockpitVectorIcons.Kind.ALERT
                        else -> iconKind
                    },
                    color,
                ),
            )

            val marker = if (failed || active) "●" else if (finished) "✓" else "○"
            card.label.text = "$marker ${context.getString(title(step))}"
            card.label.setTextColor(if (finished || active || failed) cockpit.text else cockpit.muted)

            val badgeText = when {
                failed -> context.getString(R.string.cockpit_status_failed)
                finished -> context.getString(R.string.cockpit_status_ready)
                active -> context.getString(runningBadgeRes)
                else -> context.getString(R.string.cockpit_status_waiting)
            }
            card.badge.text = badgeText
            card.badge.setTextColor(color)
            card.badge.background = CamryCockpitDrawables.iconBadge(density, soft, ColorUtils.setAlphaComponent(color, 0), radiusDp = 10f)

            val elapsedMs = when {
                parallelTask != null -> parallelTask.elapsedMillis
                visited -> state!!.durations.getValue(step)
                else -> -1L
            }
            card.time.text = when {
                elapsedMs >= 0L -> context.getString(R.string.connect_progress_seconds, seconds(elapsedMs))
                state?.outcome == ConnectionOutcome.COMPLETE -> context.getString(R.string.connect_progress_skipped)
                else -> context.getString(R.string.connect_progress_pending)
            }
            card.time.setTextColor(when {
                failed -> cockpit.danger
                finished -> cockpit.success
                active -> cockpit.text
                else -> cockpit.subtle
            })

            val hintRes = hintResourceFor(step, state)
            card.hint.text = when {
                hintRes != null -> context.getString(hintRes)
                finished -> context.getString(R.string.cockpit_card_ready_detail)
                active -> context.getString(runningBadgeRes)
                else -> context.getString(R.string.cockpit_card_waiting_detail)
            }
            card.hint.setTextColor(if (hintRes == R.string.vehicle_bluetooth_missing_hint || failed) cockpit.danger else cockpit.muted)

            val barFraction = when {
                finished -> 1f
                failed -> 1f
                elapsedMs > 0L -> (elapsedMs.toFloat() / expectedMs).coerceIn(0.08f, 0.94f)
                active -> 0.14f
                else -> 0f
            }
            card.bar.update(barFraction, color, cockpit.track, glowingTip = active)
            return Triple(finished, active, failed)
        }

        val (hsDone, hsActive, hsFailed) = updateDualCard(
            hotspotCard,
            ConnectionStep.NETWORK,
            CockpitVectorIcons.Kind.WIFI,
            cockpit.accent,
            cockpit.accentSoft,
            R.string.cockpit_status_running_hs,
            expectedMs = 5_400L,
        )
        val (btDone, btActive, btFailed) = updateDualCard(
            bluetoothCard,
            ConnectionStep.DEVICE,
            CockpitVectorIcons.Kind.BLUETOOTH,
            cockpit.btAccent,
            cockpit.btSoft,
            R.string.cockpit_status_running_bt,
            expectedMs = 3_000L,
        )

        // Update 7-node connected stepper
        val stViews = stepper
        if (stViews != null) {
            stViews.card.background = CamryCockpitDrawables.beveledCard(density, cockpit, radiusDp = 16f)
            val nodeSteps = listOf(
                ConnectionStep.PREPARATION,
                null, // Combined parallel link (hotspot + bluetooth)
                ConnectionStep.CONTROL,
                ConnectionStep.WIRELESS_BOOTSTRAP,
                ConnectionStep.WIRELESS_JOIN,
                ConnectionStep.SESSION,
                ConnectionStep.VIDEO,
            )
            val states = IntArray(7) // 0=pending, 1=active, 2=done, 3=failed
            nodeSteps.forEachIndexed { idx, step ->
                if (step == null) {
                    val status = when {
                        hsFailed || btFailed -> 3
                        hsDone && btDone -> 2
                        hsActive || btActive -> 1
                        state != null && (ConnectionStep.NETWORK in state.visited || ConnectionStep.DEVICE in state.visited) -> 2
                        else -> 0
                    }
                    states[idx] = status
                    val labelColor = when (status) {
                        3 -> cockpit.danger
                        1, 2 -> cockpit.text
                        else -> cockpit.subtle
                    }
                    stViews.labels[idx].setTextColor(labelColor)
                    // IMPORTANT: Do NOT emit duplicate connect_progress_seconds here (VehicleBluetoothHintTest counts 2 exact occurrences).
                    stViews.times[idx].text = when (status) {
                        3 -> context.getString(R.string.cockpit_status_failed)
                        2 -> "✓"
                        1 -> context.getString(R.string.cockpit_step_parallel_active)
                        else -> "—"
                    }
                    stViews.times[idx].setTextColor(when (status) {
                        3 -> cockpit.danger
                        2 -> cockpit.success
                        1 -> cockpit.accent
                        else -> cockpit.subtle
                    })
                } else {
                    val current = state != null && state.current == step && state.outcome != ConnectionOutcome.COMPLETE
                    val visited = state != null && step in state.visited
                    val failed = current && state?.outcome == ConnectionOutcome.FAILED
                    val done = (visited && !current && !failed) || (state?.outcome == ConnectionOutcome.COMPLETE && visited)
                    val active = current && !failed
                    val status = when {
                        failed -> 3
                        done -> 2
                        active -> 1
                        else -> 0
                    }
                    states[idx] = status
                    stViews.labels[idx].setTextColor(when (status) {
                        3 -> cockpit.danger
                        1, 2 -> cockpit.text
                        else -> cockpit.subtle
                    })
                    val durationMs = if (visited) state!!.durations.getValue(step) else -1L
                    stViews.times[idx].text = when {
                        status == 3 -> context.getString(R.string.cockpit_status_failed)
                        durationMs >= 0L -> context.getString(R.string.connect_progress_seconds, seconds(durationMs))
                        else -> "—"
                    }
                    stViews.times[idx].setTextColor(when (status) {
                        3 -> cockpit.danger
                        2 -> cockpit.success
                        1 -> cockpit.accent
                        else -> cockpit.subtle
                    })
                }
            }
            stViews.track.update(states, cockpit)
        }

        // Compute smooth Halo progress fraction
        val isComplete = state?.outcome == ConnectionOutcome.COMPLETE
        val isFailed = state?.outcome == ConnectionOutcome.FAILED
        val fraction = when {
            isComplete -> 1f
            state == null -> 0.06f
            else -> {
                var weight = 0f
                if (ConnectionStep.PREPARATION in state.visited) weight += 0.06f
                weight += if (hsDone) 0.24f else if (hsActive) 0.14f else 0f
                weight += if (btDone) 0.18f else if (btActive) 0.10f else 0f
                if (ConnectionStep.CONTROL in state.visited) weight += 0.10f
                if (ConnectionStep.WIRELESS_BOOTSTRAP in state.visited) weight += 0.08f
                if (ConnectionStep.WIRELESS_JOIN in state.visited) weight += 0.12f
                if (ConnectionStep.SESSION in state.visited) weight += 0.14f
                if (ConnectionStep.VIDEO in state.visited) weight += 0.06f
                val byExpected = state.expectedMillis?.takeIf { it > 0L }?.let {
                    (state.elapsedMillis.toFloat() / it).coerceIn(0.05f, 0.96f)
                }
                val blended = if (byExpected != null) (weight * 0.6f + byExpected * 0.4f) else weight
                blended.coerceIn(0.08f, 0.97f)
            }
        }
        onHaloSnapshot?.invoke(
            HaloSnapshot(
                progressFraction = fraction,
                elapsedMillis = state?.elapsedMillis ?: 0L,
                remainingMillis = state?.remainingMillis,
                attempt = state?.attempt ?: 1,
                connected = isComplete,
                failed = isFailed,
                btComplete = btDone,
                hotspotComplete = hsDone,
            ),
        )
    }

    private fun renderSummaryAndEstimate(state: ConnectionProgressSnapshot?) {
        summary.setTextColor(cockpit.text)
        estimate.setTextColor(cockpit.muted)
        if (state == null) {
            summary.text = context.getString(R.string.connect_progress_waiting)
            estimate.text = context.getString(R.string.connect_progress_learning)
        } else {
            val expected = state.expectedMillis
            summary.text = context.getString(
                R.string.connect_progress_summary,
                NumberFormat.getIntegerInstance().format(state.attempt),
                seconds(state.elapsedMillis),
                seconds(state.overallMillis),
            )
            estimate.text = when (state.outcome) {
                ConnectionOutcome.RETRYING -> context.getString(R.string.connect_progress_retrying)
                ConnectionOutcome.FAILED -> context.getString(R.string.connect_progress_failed)
                ConnectionOutcome.CANCELLED -> context.getString(R.string.connect_progress_cancelled)
                ConnectionOutcome.COMPLETE -> context.getString(R.string.connect_progress_complete, seconds(state.elapsedMillis))
                ConnectionOutcome.CONNECTING -> when {
                    state.waitingForUser -> context.getString(R.string.connect_progress_user_wait)
                    expected == null -> context.getString(R.string.connect_progress_learning)
                    state.elapsedMillis >= expected || (state.remainingMillis ?: 0) == 0L ->
                        context.getString(R.string.connect_progress_overrun)
                    else -> context.getString(
                        R.string.connect_progress_estimate,
                        seconds(state.remainingMillis ?: 0),
                        seconds(expected),
                        NumberFormat.getIntegerInstance().format(state.historySamples),
                    )
                }
            }
        }
    }

    private fun buildGenericGrid(columns: Int, steps: List<ConnectionStep>) {
        steps.chunked(columns).forEach { group ->
            val row = LinearLayout(context)
            group.forEach { _ ->
                val label = text(13f, true)
                val time = text(12f).apply {
                    setSingleLine(true)
                    fontFeatureSettings = "tnum"
                }
                val timeWidth = ceil(
                    listOf(
                        context.getString(R.string.connect_progress_seconds, seconds(TIME_COLUMN_SAMPLE_MILLIS)),
                        context.getString(R.string.connect_progress_pending),
                        context.getString(R.string.connect_progress_skipped),
                    ).maxOf { time.paint.measureText(it).toDouble() },
                ).toInt() + dp(2)
                val hint = text(12f).apply {
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    visibility = GONE
                }
                val timingRow = LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(time, LayoutParams(timeWidth, -2))
                    addView(hint, LayoutParams(0, -2, 1f).apply { marginStart = dp(TIME_HINT_GAP_DP) })
                }
                val cell = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    addView(label, LayoutParams(-1, -2))
                    addView(timingRow, LayoutParams(-1, -2))
                }
                row.addView(cell, LayoutParams(0, -2, 1f))
                cells += Cell(label, time, hint)
            }
            nodes.addView(row, LayoutParams(-1, -2))
        }
    }

    private fun renderGenericGrid(state: ConnectionProgressSnapshot?, steps: List<ConnectionStep>) {
        renderSummaryAndEstimate(state)
        steps.forEachIndexed { index, step ->
            val current = state != null && state.current == step && state.outcome != ConnectionOutcome.COMPLETE
            val visited = state != null && step in state.visited
            val active = current
            val failed = current && state?.outcome == ConnectionOutcome.FAILED
            val finished = visited && !current && !failed
            val color = when {
                failed -> cockpit.danger
                active -> cockpit.accent
                finished -> cockpit.success
                else -> cockpit.subtle
            }
            val marker = if (failed || active) "●" else if (finished) "✓" else "○"
            val (label, time, hint) = cells[index]
            label.text = "$marker ${context.getString(title(step))}"
            label.setTextColor(color)
            time.text = when {
                visited -> context.getString(R.string.connect_progress_seconds, seconds(state!!.durations.getValue(step)))
                state?.outcome == ConnectionOutcome.COMPLETE -> context.getString(R.string.connect_progress_skipped)
                else -> context.getString(R.string.connect_progress_pending)
            }
            hint.text = ""
            hint.visibility = GONE
            time.setTextColor(cockpit.muted)
        }
        val fraction = if (state?.outcome == ConnectionOutcome.COMPLETE) 1f else if (state == null) 0.1f else {
            ((state.visited.size + 0.5f) / steps.size.coerceAtLeast(1)).coerceIn(0.08f, 0.96f)
        }
        onHaloSnapshot?.invoke(
            HaloSnapshot(
                progressFraction = fraction,
                elapsedMillis = state?.elapsedMillis ?: 0L,
                remainingMillis = state?.remainingMillis,
                attempt = state?.attempt ?: 1,
                connected = state?.outcome == ConnectionOutcome.COMPLETE,
                failed = state?.outcome == ConnectionOutcome.FAILED,
                btComplete = false,
                hotspotComplete = false,
            ),
        )
    }

    private fun hintResourceFor(step: ConnectionStep, state: ConnectionProgressSnapshot?): Int? =
        if (displayedChannel == ConnectionChannel.PIONEER_WIRELESS) {
            when (step) {
                ConnectionStep.PREPARATION -> state?.tasks?.firstOrNull {
                    it.task == ConnectionTask.SYSTEM_BOOT && it.state == ConnectionTaskState.RUNNING
                }?.let { R.string.connect_progress_system_boot }
                ConnectionStep.DEVICE -> when (state?.tasks?.firstOrNull { it.task == ConnectionTask.WIRELESS_LINK }?.detail) {
                    "vehicle_bluetooth_wait" -> R.string.vehicle_bluetooth_connect_hint
                    "vehicle_bluetooth_not_connected" -> R.string.vehicle_bluetooth_missing_hint
                    else -> null
                }
                ConnectionStep.NETWORK -> state?.tasks?.firstOrNull {
                    it.task == ConnectionTask.WIRELESS_NETWORK && it.state == ConnectionTaskState.RUNNING
                }?.let { task ->
                    when (task.detail) {
                        "vehicle_wifi_enabling" -> R.string.connect_progress_wifi_enabling
                        "vehicle_wifi_wait" -> R.string.connect_progress_wifi_wait
                        else -> null
                    }
                }
                else -> null
            }
        } else null

    private fun title(step: ConnectionStep): Int {
        if (displayedChannel == ConnectionChannel.PIONEER_WIRELESS) return when (step) {
            ConnectionStep.PREPARATION -> R.string.connect_progress_vehicle_preparation
            ConnectionStep.NETWORK -> R.string.connect_progress_vehicle_hotspot
            ConnectionStep.DEVICE -> R.string.connect_progress_vehicle_bluetooth
            ConnectionStep.CONTROL -> R.string.connect_progress_vehicle_auth
            ConnectionStep.SESSION -> R.string.connect_progress_vehicle_session
            else -> ordinaryTitle(step)
        }
        return ordinaryTitle(step)
    }

    private fun ordinaryTitle(step: ConnectionStep) = when (step) {
        ConnectionStep.WIRELESS_BOOTSTRAP -> R.string.connect_progress_vehicle_bootstrap
        ConnectionStep.WIRELESS_JOIN -> R.string.connect_progress_vehicle_join
        ConnectionStep.PERMISSIONS -> R.string.connect_progress_permissions
        ConnectionStep.CHANNEL -> R.string.connect_progress_channel
        ConnectionStep.PREPARATION -> R.string.connect_progress_preparation
        ConnectionStep.DEVICE -> R.string.connect_progress_device
        ConnectionStep.CONTROL -> R.string.connect_progress_control
        ConnectionStep.NETWORK -> R.string.connect_progress_network
        ConnectionStep.SESSION -> R.string.connect_progress_session
        ConnectionStep.VIDEO -> R.string.connect_progress_video
    }

    private fun seconds(millis: Long): String = NumberFormat.getNumberInstance().apply {
        minimumFractionDigits = 1; maximumFractionDigits = 1
    }.format(millis / 1000.0)

    private fun text(size: Float, bold: Boolean = false) = TextView(context).apply {
        textSize = size
        gravity = Gravity.START
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    /** Sleek rounded progress bar with optional glowing leading tip dot. */
    private class CockpitBarView(context: Context) : View(context) {
        private var fraction = 0f
        private var fillColor = CamryCockpitColors.DARK.accent
        private var trackColor = CamryCockpitColors.DARK.track
        private var glowingTip = false
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()

        fun update(fraction: Float, fillColor: Int, trackColor: Int, glowingTip: Boolean) {
            this.fraction = fraction.coerceIn(0f, 1f)
            this.fillColor = fillColor
            this.trackColor = trackColor
            this.glowingTip = glowingTip
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            val h = height.toFloat()
            val barH = 5f * d
            val top = (h - barH) * 0.5f
            val r = barH * 0.5f
            paint.color = trackColor
            rect.set(0f, top, width.toFloat(), top + barH)
            canvas.drawRoundRect(rect, r, r, paint)
            if (fraction > 0f) {
                val endX = (width * fraction).coerceAtLeast(barH).coerceAtMost(width.toFloat())
                paint.color = fillColor
                rect.set(0f, top, endX, top + barH)
                canvas.drawRoundRect(rect, r, r, paint)
                if (glowingTip) {
                    val tipR = 4.6f * d
                    paint.color = ColorUtils.setAlphaComponent(fillColor, 95)
                    canvas.drawCircle(endX.coerceIn(tipR, width - tipR), h * 0.5f, tipR, paint)
                    paint.color = fillColor
                    canvas.drawCircle(endX.coerceIn(tipR, width - tipR), h * 0.5f, 2.8f * d, paint)
                }
            }
        }
    }

    /** Connected horizontal 7-node stepper track rendered via Canvas. */
    private class StepperTrackView(context: Context) : View(context) {
        private var states = IntArray(7)
        private var colors = CamryCockpitColors.DARK
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val checkPath = android.graphics.Path()

        fun update(states: IntArray, colors: CamryCockpitColors) {
            this.states = states.copyOf()
            this.colors = colors
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val count = states.size
            if (count == 0) return
            val d = resources.displayMetrics.density
            val cy = height * 0.5f
            val stepW = width.toFloat() / count
            val nodeR = 6.2f * d

            // Draw connecting segments first
            linePaint.strokeWidth = 2f * d
            for (i in 0 until count - 1) {
                val x1 = stepW * (i + 0.5f)
                val x2 = stepW * (i + 1.5f)
                linePaint.color = if (states[i] == 2) colors.success else colors.track
                canvas.drawLine(x1, cy, x2, cy, linePaint)
            }

            // Draw nodes
            for (i in 0 until count) {
                val cx = stepW * (i + 0.5f)
                val st = states[i]
                val col = when (st) {
                    3 -> colors.danger
                    2 -> colors.success
                    1 -> colors.accent
                    else -> colors.subtle
                }
                if (st == 1) {
                    paint.style = Paint.Style.FILL
                    paint.color = ColorUtils.setAlphaComponent(colors.accent, 64)
                    canvas.drawCircle(cx, cy, nodeR + 3.2f * d, paint)
                }
                paint.style = Paint.Style.FILL
                paint.color = if (st == 2 || st == 3) col else colors.bgTop
                canvas.drawCircle(cx, cy, nodeR, paint)
                linePaint.strokeWidth = 1.6f * d
                linePaint.color = col
                canvas.drawCircle(cx, cy, nodeR, linePaint)

                if (st == 2) {
                    linePaint.strokeWidth = 1.7f * d
                    linePaint.color = if (colors.isNight) android.graphics.Color.rgb(6, 20, 12) else android.graphics.Color.WHITE
                    checkPath.reset()
                    checkPath.moveTo(cx - 2.8f * d, cy + 0.2f * d)
                    checkPath.lineTo(cx - 0.8f * d, cy + 2.2f * d)
                    checkPath.lineTo(cx + 3.0f * d, cy - 2.0f * d)
                    canvas.drawPath(checkPath, linePaint)
                } else if (st == 1) {
                    paint.color = col
                    canvas.drawCircle(cx, cy, 2.4f * d, paint)
                }
            }
        }
    }

    private companion object {
        const val TIME_COLUMN_SAMPLE_MILLIS = 9_999_900L
        const val TIME_HINT_GAP_DP = 6
    }
}
