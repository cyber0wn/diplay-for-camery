package com.shilapi.xcertplay.connection

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], manifest = Config.NONE)
class ConnectionHaloViewTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun haloRendersAllStatesAndNightModesWithoutError() {
        val halo = ConnectionHaloView(context)
        halo.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(336, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(296, android.view.View.MeasureSpec.EXACTLY),
        )
        halo.layout(0, 0, 336, 296)
        val bitmap = Bitmap.createBitmap(336, 296, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        for (night in listOf(true, false)) {
            halo.setNight(night)
            halo.updateState(progressFraction = 0.36f, connected = false, failed = false, btComplete = true, hotspotComplete = false)
            halo.triggerMilestonePulse(isError = false)
            halo.draw(canvas)

            halo.updateState(progressFraction = 1f, connected = true, failed = false, btComplete = true, hotspotComplete = true)
            halo.draw(canvas)

            halo.updateState(progressFraction = 0.4f, connected = false, failed = true, btComplete = false, hotspotComplete = false)
            halo.draw(canvas)
        }
        assertTrue(bitmap.getPixel(168, 148) != 0)
        bitmap.recycle()
    }

    @Test fun backdropDrawsInBothNightAndDayModes() {
        val bitmap = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val drawable = CamryCockpitBackdropDrawable(night = true, density = 1f)
        drawable.bounds = Rect(0, 0, 1280, 720)
        drawable.draw(canvas)
        val darkPixel = bitmap.getPixel(640, 360)

        drawable.setNight(false)
        drawable.draw(canvas)
        val lightPixel = bitmap.getPixel(640, 360)

        assertTrue(darkPixel != lightPixel)
        bitmap.recycle()
    }

    @Test fun cockpitVectorIconsDrawCleanly() {
        val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        for (kind in CockpitVectorIcons.Kind.entries) {
            val icon = CockpitVectorIcons.drawable(kind, CamryCockpitColors.DARK.accent)
            icon.bounds = Rect(0, 0, 48, 48)
            icon.draw(canvas)
        }
        bitmap.recycle()
    }
}
