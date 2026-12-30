package exh.uconfig

import android.webkit.CookieManager
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import exh.ui.login.LoginController
import okhttp3.Response

/**
 * Cookies E-Hentai uses to track what an account is entitled to. Without them the site refuses the
 * higher image resolutions and falls back to Auto, whatever the settings profile says.
 */
object EHPerkCookies {
    /** Granted by account status (donators). */
    const val STAR_COOKIE = "star"

    /** Granted by purchased hath perks. */
    const val HATH_PERKS_COOKIE = "hath_perks"

    private val SITES = listOf("https://e-hentai.org/", "https://exhentai.org/")

    /** Forget the cookies of the previous account. */
    fun clear(prefs: PreferencesHelper) {
        prefs.eh_starCookie().set("")
        prefs.eh_hathPerksCookies().set("")
    }

    /** Copy the cookies from the WebView, if it is logged in to the same account as the app. */
    fun importFromWebView(prefs: PreferencesHelper) {
        SITES.forEach { site ->
            val cookies =
                CookieManager.getInstance().getCookie(site).orEmpty()
                    .split(";")
                    .associate { it.substringBefore('=').trim() to it.substringAfter('=', "").trim() }
            val memberId = cookies[LoginController.MEMBER_ID_COOKIE]
            if (!memberId.isNullOrBlank() && memberId == prefs.memberIdVal().get()) {
                cookies.forEach { (name, value) -> store(prefs, name, value) }
            }
        }
    }

    /** Store the cookies set by [response]. */
    fun importFromResponse(
        prefs: PreferencesHelper,
        response: Response
    ) {
        response.headers("Set-Cookie").forEach {
            val pair = it.substringBefore(';')
            store(prefs, pair.substringBefore('=').trim(), pair.substringAfter('=', "").trim())
        }
    }

    private fun store(
        prefs: PreferencesHelper,
        name: String,
        value: String
    ) {
        // "deleted" is what the site sends to expire a cookie
        if (value.isBlank() || value == "deleted") return
        when (name) {
            STAR_COOKIE -> prefs.eh_starCookie().set(value)
            HATH_PERKS_COOKIE -> prefs.eh_hathPerksCookies().set(value)
        }
    }
}
