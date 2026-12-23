package com.shilapi.xcertplay

import android.app.LocaleManager
import android.content.Context
import android.os.LocaleList
import android.view.View
import com.shilapi.xcertplay.host.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AppLocaleTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(LocaleManager::class.java)
    private val preferences get() = context.getSharedPreferences("diplay", Context.MODE_PRIVATE)

    @Test fun pickerOffersSimplifiedChineseAndEnglishOnly() {
        assertEquals(listOf(AppLocale.SIMPLIFIED_CHINESE, AppLocale.ENGLISH), AppLocale.ALL)
    }

    @Test fun englishSystemDefaultsToEnglish() {
        assertEquals(AppLocale.ENGLISH, AppLocale.preference(context))
        AppLocale.wrap(context)
        // English is written explicitly; leaving it empty would also follow the system.
        assertEquals("en", manager.applicationLocales.toLanguageTags())
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
    fun chineseSystemDefaultsToSimplifiedChinese() {
        assertEquals(AppLocale.SIMPLIFIED_CHINESE, AppLocale.preference(context))
        AppLocale.wrap(context)
        assertEquals("zh-CN", manager.applicationLocales.toLanguageTags())
    }

    @Test fun englishChoiceRoundTrips() {
        AppLocale.save(context, AppLocale.ENGLISH)
        assertEquals("en", manager.applicationLocales.toLanguageTags())
        assertEquals(AppLocale.ENGLISH, AppLocale.preference(context))
        assertSame(context, AppLocale.wrap(context))
    }

    @Test fun simplifiedChineseChoiceRoundTrips() {
        AppLocale.save(context, AppLocale.SIMPLIFIED_CHINESE)
        assertEquals("zh-CN", manager.applicationLocales.toLanguageTags())
        assertEquals(AppLocale.SIMPLIFIED_CHINESE, AppLocale.preference(context))
    }

    @Test fun traditionalSystemLanguageResolvesToSimplifiedChinese() {
        for (tag in listOf("zh-TW", "zh-HK", "zh-MO", "zh-Hant")) {
            manager.applicationLocales = LocaleList.forLanguageTags(tag)
            assertEquals(tag, AppLocale.SIMPLIFIED_CHINESE, AppLocale.preference(context))
        }
    }

    @Test @Config(sdk = [28, 32])
    fun olderAndroidWrapsChineseWithoutChangingGlobalResources() {
        val original = context.resources.configuration.locales.toLanguageTags()
        AppLocale.save(context, AppLocale.SIMPLIFIED_CHINESE)
        val wrapped = AppLocale.wrap(context)
        assertEquals(Locale.SIMPLIFIED_CHINESE, wrapped.resources.configuration.locales[0])
        assertEquals(View.LAYOUT_DIRECTION_LTR, wrapped.resources.configuration.layoutDirection)
        assertEquals(original, context.resources.configuration.locales.toLanguageTags())
    }

    @Test @Config(sdk = [28, 29, 30, 31, 32])
    fun englishWrapsEnglishResourcesOnOlderAndroid() {
        AppLocale.save(context, AppLocale.ENGLISH)
        val wrapped = AppLocale.wrap(context)
        assertEquals("en", wrapped.resources.configuration.locales.toLanguageTags())
        assertEquals("App language", wrapped.getString(R.string.language_app_language))
    }

    @Test fun legacyTraditionalPreferenceMigratesToSimplifiedChinese() {
        preferences.edit().putString("app_language", AppLocale.TRADITIONAL_CHINESE).commit()
        AppLocale.wrap(context)
        assertEquals("zh-CN", manager.applicationLocales.toLanguageTags())
        assertEquals(AppLocale.SIMPLIFIED_CHINESE, AppLocale.preference(context))
    }

    @Test fun legacyUnsupportedPreferenceMigratesToSimplifiedChinese() {
        preferences.edit().putString("app_language", AppLocale.ARABIC).commit()
        AppLocale.wrap(context)
        assertEquals("zh-CN", manager.applicationLocales.toLanguageTags())
        assertEquals(AppLocale.SIMPLIFIED_CHINESE, AppLocale.preference(context))
    }

    @Test fun existingEnglishSystemChoiceIsKept() {
        manager.applicationLocales = LocaleList.forLanguageTags("en")
        assertEquals(AppLocale.ENGLISH, AppLocale.preference(context))
        AppLocale.wrap(context)
        assertEquals("en", manager.applicationLocales.toLanguageTags())
    }
}
