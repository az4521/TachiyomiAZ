package exh.uconfig

import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.source.SourceManager
import eu.kanade.tachiyomi.source.online.all.EHentai
import eu.kanade.tachiyomi.util.asJsoup
import exh.EH_SOURCE_ID
import exh.EXH_SOURCE_ID
import exh.log.maybeInjectEHLogger
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import uy.kohesive.injekt.injectLazy
import java.io.IOException

class EHConfigurator {
    private val prefs: PreferencesHelper by injectLazy()
    private val sources: SourceManager by injectLazy()

    private val configuratorClient =
        OkHttpClient.Builder()
            .maybeInjectEHLogger()
            // Keep these as soon as they are seen, so that the profile upload already sends them
            .addInterceptor { chain ->
                chain.proceed(chain.request()).also { EHPerkCookies.importFromResponse(prefs, it) }
            }
            .build()

    private fun EHentai.requestWithCreds(sp: Int = 1) =
        Request.Builder()
            .addHeader("Cookie", cookiesHeader(sp = sp))

    private fun EHentai.execProfileActions(
        action: String,
        name: String,
        set: String,
        sp: Int
    ) = configuratorClient.newCall(
        requestWithCreds(sp)
            .url(uconfigUrl)
            .post(
                FormBody.Builder()
                    .add("profile_action", action)
                    .add("profile_name", name)
                    .add("profile_set", set)
                    .build()
            )
            .build()
    )
        .execute()

    private val EHentai.uconfigUrl get() = baseUrl + UCONFIG_URL

    fun configureAll() {
        val ehSource = sources.get(EH_SOURCE_ID) as EHentai
        val exhSource = sources.get(EXH_SOURCE_ID) as EHentai

        EHPerkCookies.importFromWebView(prefs)

        // Get hath perks
        val perksPage =
            configuratorClient.newCall(
                ehSource.requestWithCreds()
                    .url(HATH_PERKS_URL)
                    .build()
            )
                .execute().asJsoup()

        val hathPerks = EHHathPerksResponse()

        perksPage.select(".stuffbox tr").forEach {
            val name = it.child(0).text().lowercase()
            val purchased = it.child(2).getElementsByTag("form").isEmpty()

            when (name) {
                // Thumbnail rows
                "more thumbs" -> hathPerks.moreThumbs = purchased
                "thumbs up" -> hathPerks.thumbsUp = purchased
                "all thumbs" -> hathPerks.allThumbs = purchased

                // Pagination sizing
                "paging enlargement i" -> hathPerks.pagingEnlargementI = purchased
                "paging enlargement ii" -> hathPerks.pagingEnlargementII = purchased
                "paging enlargement iii" -> hathPerks.pagingEnlargementIII = purchased
            }
        }

        Timber.d("Hath perks: $hathPerks")

        // Configure both sites before reporting a rejected setting on either of them
        val rejected = listOf(ehSource, exhSource).filterNot { configure(it, hathPerks) }
        if (rejected.isNotEmpty()) {
            throw IllegalStateException(
                "The image quality setting was not accepted by ${rejected.joinToString { it.name }}. " +
                    "Your account may not be allowed to use this resolution, or may be over its image limit."
            )
        }
    }

    /**
     * Uploads the app's settings profile to [source].
     *
     * @return false if the site did not keep the requested image size
     */
    fun configure(
        source: EHentai,
        hathPerks: EHHathPerksResponse
    ): Boolean {
        // Delete old app profiles
        val scanReq = source.requestWithCreds().url(source.uconfigUrl).build()
        val resp = configuratorClient.newCall(scanReq).execute().asJsoup()
        var lastDoc = resp
        resp.select(PROFILE_SELECTOR).forEach {
            if (it.text() == PROFILE_NAME) {
                val id = it.attr("value")
                // Delete old profile
                lastDoc = source.execProfileActions("delete", "", id, id.toInt()).asJsoup()
            }
        }

        // Find available profile slot
        val availableProfiles = (1..3).toMutableList()
        lastDoc.select(PROFILE_SELECTOR).forEach {
            availableProfiles.remove(it.attr("value").toInt())
        }

        // No profile slots left :(
        if (availableProfiles.isEmpty()) {
            throw IllegalStateException("You are out of profile slots on ${source.name}, please delete a profile!")
        }
        // Create profile in available slot

        val slot = availableProfiles.first()
        val response =
            source.execProfileActions(
                "create",
                PROFILE_NAME,
                slot.toString(),
                1
            )

        // Build new profile
        val form = EhUConfigBuilder().build(hathPerks)

        // Send new profile to server
        configuratorClient.newCall(
            source.requestWithCreds(sp = slot)
                .url(source.uconfigUrl)
                .post(form)
                .build()
        ).execute().use {
            if (!it.isSuccessful) {
                throw IOException("Uploading settings to ${source.name} failed with HTTP ${it.code}")
            }
        }

        // Persist slot + sk
        source.spPref().set(slot)

        val keyCookie =
            response.headers.toMultimap()["Set-Cookie"]?.find {
                it.startsWith("sk=")
            }?.removePrefix("sk=")?.substringBefore(';')
        val sessionCookie =
            response.headers.toMultimap()["Set-Cookie"]?.find {
                it.startsWith("s=")
            }?.removePrefix("s=")?.substringBefore(';')

        if (keyCookie != null) {
            prefs.eh_settingsKey().set(keyCookie)
        }
        if (sessionCookie != null) {
            prefs.eh_sessionCookie().set(sessionCookie)
        }

        return isImageSizeApplied(source, slot, form)
    }

    /**
     * Reads the profile back, as the site ignores values it doesn't accept without an error.
     */
    private fun isImageSizeApplied(
        source: EHentai,
        slot: Int,
        form: FormBody
    ): Boolean {
        val requested = (0 until form.size).first { form.name(it) == Entry.IMAGE_SIZE_KEY }.let(form::value)
        val actual =
            configuratorClient.newCall(
                source.requestWithCreds(sp = slot).url(source.uconfigUrl).build()
            )
                .execute().asJsoup()
                .selectFirst("input[name=${Entry.IMAGE_SIZE_KEY}][checked]")
                ?.attr("value")

        Timber.d("Image size on ${source.name}: requested $requested, got $actual")

        // If the page can't be read there is nothing to compare against, don't report a failure
        return actual == null || actual == requested
    }

    companion object {
        private const val PROFILE_NAME = "TachiyomiEH App"
        private const val UCONFIG_URL = "/uconfig.php"

        // Always use E-H here as EXH does not have a perks page
        private const val HATH_PERKS_URL = "https://e-hentai.org/hathperks.php"
        private const val PROFILE_SELECTOR = "[name=profile_set] > option"
    }
}
