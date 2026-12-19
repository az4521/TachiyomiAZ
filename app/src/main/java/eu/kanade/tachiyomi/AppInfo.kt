package eu.kanade.tachiyomi

import eu.kanade.tachiyomi.data.preference.PreferenceValues
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.util.system.ImageUtil
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Used by extensions.
 *
 * @since extension-lib 1.3
 */
object AppInfo {
    fun getVersionCode() = BuildConfig.VERSION_CODE

    fun getVersionName() = BuildConfig.VERSION_NAME

    // @since extension-lib 1.5
    fun getSupportedImageMimeTypes() = ImageUtil.ImageType.entries.map { it.mime }

    // @since tachiyomix 1.7
    fun getMaxContentRating(): SManga.ContentRating =
        when (Injekt.get<PreferencesHelper>().allowNsfwSource().get()) {
            PreferenceValues.NsfwAllowance.ALLOWED -> SManga.ContentRating.Adults
            PreferenceValues.NsfwAllowance.PARTIAL -> SManga.ContentRating.Mature
            PreferenceValues.NsfwAllowance.BLOCKED -> SManga.ContentRating.Teen
        }
}
