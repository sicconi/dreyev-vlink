package com.dreyev.vlink

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import com.dreyev.vlink.obd.LocalCommands
import com.dreyev.vlink.ui.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test

/** The logo dial, the first-time tour and the guide on phones and tablets. */
class OpeningScreenshotTest {
    @get:Rule
    val paparazzi = Paparazzi(maxPercentDifference = 0.1)

    /** Window sizes in dp; the smallest phone matters most, that's where things stop fitting. */
    private enum class Win(val w: Int, val h: Int) { PHONE(393, 852), PHONE_WIDE(852, 393), SMALL(360, 640), SMALL_WIDE(640, 360), TABLET(1280, 800), TABLET_TALL(800, 1280) }

    private fun shot(win: Win, theme: ThemeMode = ThemeMode.DARK, light: Boolean = false, font: Float = 1f, content: @Composable () -> Unit) {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(
            screenWidth = win.w * 2, screenHeight = win.h * 2, xdpi = 320, ydpi = 320, density = Density.XHIGH, fontScale = font,
            orientation = if (win.w > win.h) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
        ))
        paparazzi.snapshot {
            VLinkTheme(theme) {
                // Status and gesture bars, as on the phone.
                Box(Modifier.fillMaxSize().background(if (light) TourBackground else C.bg).padding(top = 24.dp, bottom = 16.dp)) { content() }
            }
        }
    }

    private val ready = listOf(ReadyItem("VLink adapter", "Connected", Ready.OK), ReadyItem("Road camera", "Needs access", Ready.OFF), ReadyItem("GPS", "Searching", Ready.WAIT))
    private fun quick(win: Win, theme: ThemeMode = ThemeMode.DARK, font: Float = 1f) = shot(win, theme, font = font) { QuickStartScreen(ready, { 0.66f }, {}, {}) }
    private fun tour(page: TourPage, win: Win = Win.PHONE, font: Float = 1f) {
        val pages = TourPage.entries - TourPage.READY + TourPage.READY.takeIf { page == it }.let { listOfNotNull(it) }
        shot(win, light = true, font = font) { TourScreen(pages, rememberPagerState(pages.indexOf(page)) { pages.size }, {}, {}, {}) }
    }
    private fun guide(tab: GuideTab, win: Win = Win.PHONE, theme: ThemeMode = ThemeMode.DARK, font: Float = 1f) =
        shot(win, theme, font = font) { GuideScreen(tab, {}, hands = true, {}, {}, {}) }

    @Test fun quickPhone() = quick(Win.PHONE)
    @Test fun quickPhoneLight() = quick(Win.PHONE, ThemeMode.LIGHT)
    @Test fun quickPhoneWide() = quick(Win.PHONE_WIDE)
    @Test fun quickSmall() = quick(Win.SMALL)
    @Test fun quickSmallWideBigFont() = quick(Win.SMALL_WIDE, font = 1.3f)
    @Test fun quickTablet() = quick(Win.TABLET)
    @Test fun quickTabletTall() = quick(Win.TABLET_TALL)

    @Test fun tourLive() = tour(TourPage.LIVE)
    @Test fun tourRoad() = tour(TourPage.ROAD)
    @Test fun tourVoice() = tour(TourPage.VOICE)
    @Test fun tourAccess() = tour(TourPage.ACCESS)
    @Test fun tourConnect() = tour(TourPage.CONNECT)
    @Test fun tourReady() = tour(TourPage.READY)
    @Test fun tourConnectSmallBigFont() = tour(TourPage.CONNECT, Win.SMALL, 1.3f)
    @Test fun tourAccessSmall() = tour(TourPage.ACCESS, Win.SMALL)
    @Test fun tourLiveWide() = tour(TourPage.LIVE, Win.PHONE_WIDE)
    @Test fun tourConnectSmallWide() = tour(TourPage.CONNECT, Win.SMALL_WIDE)
    @Test fun tourAccessWide() = tour(TourPage.ACCESS, Win.PHONE_WIDE)
    @Test fun tourTablet() = tour(TourPage.LIVE, Win.TABLET)
    @Test fun tourTabletTall() = tour(TourPage.ROAD, Win.TABLET_TALL)

    @Test fun guideFeatures() = guide(GuideTab.FEATURES)
    @Test fun guideFeaturesLight() = guide(GuideTab.FEATURES, theme = ThemeMode.LIGHT)
    @Test fun guidePages() = guide(GuideTab.PAGES)
    @Test fun guidePagesLight() = guide(GuideTab.PAGES, theme = ThemeMode.LIGHT)
    @Test fun guidePagesSmall() = guide(GuideTab.PAGES, Win.SMALL)
    @Test fun guideCommands() = guide(GuideTab.COMMANDS)
    @Test fun guideCommandsSmallBigFont() = guide(GuideTab.COMMANDS, Win.SMALL, font = 1.3f)
    @Test fun guideFeaturesWide() = guide(GuideTab.FEATURES, Win.PHONE_WIDE)
    @Test fun guidePagesTablet() = guide(GuideTab.PAGES, Win.TABLET)
    @Test fun guideCommandsTablet() = guide(GuideTab.COMMANDS, Win.TABLET)

    /** Tapping a phrase runs it, so each one must be a command the phone knows; questions go to Gemini. */
    @Test fun everyPhraseWorks() {
        for (g in GuideCommands) for (p in g.phrases) if (g.gemini) assertEquals(p, null, LocalCommands.parse(p)) else assertNotNull(p, LocalCommands.parse(p))
    }
}
