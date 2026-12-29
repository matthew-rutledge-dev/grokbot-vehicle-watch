package dev.vehiclewatch.wear.glance

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.NoDataComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import dev.vehiclewatch.wear.MainActivity
import dev.vehiclewatch.wear.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class VehicleWatchComplicationService : SuspendingComplicationDataSourceService() {
    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? =
        withContext(Dispatchers.IO) {
            val snapshot = GlanceUpdater.read(applicationContext)
            build(
                request.complicationType,
                GlanceMapper.complication(snapshot, System.currentTimeMillis()),
                openApp(),
            )
        }

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        build(
            type,
            ComplicationState(78, "78%", "Locked", "VehicleWatch. Battery 78 percent. Locked"),
            null,
        )

    private fun openApp(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun plain(value: String) = PlainComplicationText.Builder(value).build()

    private fun build(type: ComplicationType, state: ComplicationState, tap: PendingIntent?): ComplicationData {
        val description = plain(state.contentDescription)
        val mono = MonochromaticImage.Builder(
            Icon.createWithResource(this, R.drawable.ic_vehiclewatch_complication),
        ).build()
        return when (type) {
            ComplicationType.SHORT_TEXT ->
                ShortTextComplicationData.Builder(plain(state.text), description)
                    .setTitle(plain(state.title))
                    .setMonochromaticImage(mono)
                    .setTapAction(tap)
                    .build()
            ComplicationType.RANGED_VALUE ->
                RangedValueComplicationData.Builder(
                    value = (state.batteryPercent ?: 0).toFloat(),
                    min = 0f,
                    max = 100f,
                    contentDescription = description,
                )
                    .setText(plain(state.text))
                    .setTitle(plain(state.title))
                    .setMonochromaticImage(mono)
                    .setTapAction(tap)
                    .build()
            ComplicationType.MONOCHROMATIC_IMAGE ->
                MonochromaticImageComplicationData.Builder(mono, description)
                    .setTapAction(tap)
                    .build()
            ComplicationType.SMALL_IMAGE ->
                SmallImageComplicationData.Builder(
                    SmallImage.Builder(
                        Icon.createWithResource(this, R.drawable.ic_vehiclewatch_complication_small),
                        SmallImageType.ICON,
                    ).build(),
                    description,
                )
                    .setTapAction(tap)
                    .build()
            else -> NoDataComplicationData()
        }
    }
}
