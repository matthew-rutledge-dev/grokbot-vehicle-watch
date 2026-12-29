package dev.vehiclewatch.wear.glance

import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.ActionBuilders.AndroidActivity
import androidx.wear.protolayout.ActionBuilders.LaunchAction
import androidx.wear.protolayout.ActionBuilders.LoadAction
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.LayoutElementBuilders.Box
import androidx.wear.protolayout.LayoutElementBuilders.Column
import androidx.wear.protolayout.LayoutElementBuilders.FontStyle
import androidx.wear.protolayout.LayoutElementBuilders.Layout
import androidx.wear.protolayout.LayoutElementBuilders.LayoutElement
import androidx.wear.protolayout.LayoutElementBuilders.Row
import androidx.wear.protolayout.LayoutElementBuilders.Spacer
import androidx.wear.protolayout.LayoutElementBuilders.Text
import androidx.wear.protolayout.ModifiersBuilders.Background
import androidx.wear.protolayout.ModifiersBuilders.Clickable
import androidx.wear.protolayout.ModifiersBuilders.Corner
import androidx.wear.protolayout.ModifiersBuilders.Modifiers
import androidx.wear.protolayout.ModifiersBuilders.Padding
import androidx.wear.protolayout.ModifiersBuilders.Semantics
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders.TimeInterval
import androidx.wear.protolayout.TimelineBuilders.Timeline
import androidx.wear.protolayout.TimelineBuilders.TimelineEntry
import androidx.wear.tiles.RequestBuilders.ResourcesRequest
import androidx.wear.tiles.RequestBuilders.TileRequest
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import dev.vehiclewatch.wear.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class VehicleWatchTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onTileRequest(requestParams: TileRequest): ListenableFuture<Tile> =
        CallbackToFutureAdapter.getFuture { completer ->
            val job = scope.launch {
                try {
                    val clickId = requestParams.currentState.lastClickableId
                    val snapshot = GlanceUpdater.read(applicationContext)
                    val isLock = GlanceMapper.click(clickId, snapshot.enrolled) == TileClick.LOCK
                    if (isLock) TileLockRunner.start(applicationContext, clickId)
                    val now = System.currentTimeMillis()
                    val feedback = if (isLock) "Locking…" else TileLockRunner.feedback()
                    val timeline = Timeline.Builder()

                    // Advance the displayed age locally, without any network or vehicle wake.
                    if (snapshot.enrolled && snapshot.status != null) {
                        val offsets = listOf(0L, 1L, 2L, 5L, 10L, 15L, 30L, 60L).map { it * 60_000L }
                        offsets.forEachIndexed { index, offset ->
                            val start = if (index == 0) 0L else now + offset
                            val at = now + offset
                            // Feedback expires; later timeline entries show only the cache age.
                            val entry = TimelineEntry.Builder().setLayout(
                                Layout.Builder().setRoot(
                                    render(
                                        GlanceMapper.tile(snapshot, at, if (index == 0) feedback else null),
                                        requestParams.deviceConfiguration.screenWidthDp,
                                    ),
                                ).build(),
                            )
                            if (index < offsets.lastIndex) {
                                entry.setValidity(
                                    TimeInterval.Builder()
                                        .setStartMillis(start)
                                        .setEndMillis(now + offsets[index + 1] - 1)
                                        .build(),
                                )
                            }
                            // The final entry is the default layout and remains valid indefinitely.
                            timeline.addTimelineEntry(entry.build())
                        }
                    } else {
                        timeline.addTimelineEntry(
                            TimelineEntry.Builder().setLayout(
                                Layout.Builder().setRoot(
                                    render(
                                        GlanceMapper.tile(snapshot, now, feedback),
                                        requestParams.deviceConfiguration.screenWidthDp,
                                    ),
                                ).build(),
                            ).build(),
                        )
                    }
                    completer.set(
                        Tile.Builder()
                            .setResourcesVersion(RESOURCES_VERSION)
                            .setTileTimeline(timeline.build())
                            .setFreshnessIntervalMillis(REFRESH_MILLIS)
                            .build(),
                    )
                } catch (e: CancellationException) {
                    completer.setCancelled()
                    throw e
                } catch (e: Exception) {
                    completer.setException(e)
                }
            }
            completer.addCancellationListener({ job.cancel() }, { it.run() })
            "VehicleWatch tile"
        }

    override fun onTileResourcesRequest(
        requestParams: ResourcesRequest,
    ): ListenableFuture<ResourceBuilders.Resources> =
        CallbackToFutureAdapter.getFuture { completer ->
            completer.set(ResourceBuilders.Resources.Builder().setVersion(RESOURCES_VERSION).build())
            "VehicleWatch tile resources"
        }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render(state: TileState, screenWidthDp: Int): LayoutElement {
        val width = if (screenWidthDp > 0) screenWidthDp else 192
        val column = Column.Builder()
            .setWidth(dp((width * 0.82f)))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
        column.addContent(text(state.headline, 13f, GREEN, bold = true))
        if (state.battery.isNotEmpty()) {
            column.addContent(gap(2f))
            column.addContent(text(state.battery, 36f, WHITE, bold = true))
        }
        column.addContent(gap(4f))
        column.addContent(text(state.details, 14f, WHITE, maxLines = 2))
        if (state.freshness.isNotEmpty()) {
            column.addContent(gap(3f))
            column.addContent(text(state.freshness, 11f, if (state.stale) AMBER else MUTED, maxLines = 2))
        }
        column.addContent(gap(10f))

        val row = Row.Builder().setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
        state.chips.forEachIndexed { index, chip ->
            if (index > 0) row.addContent(Spacer.Builder().setWidth(dp(6f)).build())
            val chipWidth = if (state.chips.size == 1) width * 0.62f else (width * 0.80f - 6f) / 2f
            val clickable = when (chip) {
                TileChip.LOCK -> Clickable.Builder()
                    .setId(TileChip.LOCK.id)
                    .setOnClick(LoadAction.Builder().build())
                    .build()
                TileChip.OPEN -> openClickable(TileChip.OPEN.id)
            }
            val primary = chip == TileChip.LOCK
            row.addContent(
                Box.Builder()
                    .setWidth(dp(chipWidth))
                    .setHeight(dp(44f))
                    .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                    .setModifiers(
                        Modifiers.Builder()
                            .setClickable(clickable)
                            .setBackground(
                                Background.Builder()
                                    .setColor(argb(if (primary) GREEN else DARK_GREEN))
                                    .setCorner(Corner.Builder().setRadius(dp(22f)).build())
                                    .build(),
                            )
                            .setSemantics(
                                Semantics.Builder()
                                    .setContentDescription(if (primary) "Lock car" else "Open VehicleWatch")
                                    .build(),
                            )
                            .build(),
                    )
                    .addContent(text(chip.label, 14f, if (primary) BLACK else WHITE, bold = true))
                    .build(),
            )
        }
        column.addContent(row.build())

        return Box.Builder()
            .setWidth(expand())
            .setHeight(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                Modifiers.Builder()
                    .setBackground(Background.Builder().setColor(argb(BLACK)).build())
                    .setPadding(Padding.Builder().setAll(dp(8f)).build())
                    .setClickable(openClickable("vehicle_tile_background"))
                    .build(),
            )
            .addContent(column.build())
            .build()
    }

    private fun openClickable(id: String): Clickable =
        Clickable.Builder()
            .setId(id)
            .setOnClick(
                LaunchAction.Builder()
                    .setAndroidActivity(
                        AndroidActivity.Builder()
                            .setPackageName(packageName)
                            .setClassName(MainActivity::class.java.name)
                            .build(),
                    )
                    .build(),
            )
            .build()

    private fun text(
        value: String,
        size: Float,
        color: Int,
        bold: Boolean = false,
        maxLines: Int = 1,
    ): LayoutElement {
        val font = FontStyle.Builder().setSize(sp(size)).setColor(argb(color))
        if (bold) font.setWeight(LayoutElementBuilders.FONT_WEIGHT_BOLD)
        return Text.Builder()
            .setText(value)
            .setFontStyle(font.build())
            .setMaxLines(maxLines)
            .setMultilineAlignment(LayoutElementBuilders.TEXT_ALIGN_CENTER)
            .setOverflow(LayoutElementBuilders.TEXT_OVERFLOW_ELLIPSIZE)
            .build()
    }

    private fun gap(height: Float): LayoutElement = Spacer.Builder().setHeight(dp(height)).build()

    private companion object {
        const val RESOURCES_VERSION = "1"
        const val REFRESH_MILLIS = 15 * 60_000L
        val GREEN = 0xFF9BD9B3.toInt()
        val DARK_GREEN = 0xFF1B4D3E.toInt()
        val WHITE = 0xFFF2F7F3.toInt()
        val MUTED = 0xFFB8C4BC.toInt()
        val AMBER = 0xFFFFD180.toInt()
        val BLACK = 0xFF000000.toInt()
    }
}
