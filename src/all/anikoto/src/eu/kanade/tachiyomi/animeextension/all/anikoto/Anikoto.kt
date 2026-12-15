package eu.kanade.tachiyomi.animeextension.all.anikoto

import android.util.Base64
import eu.kanade.tachiyomi.multisrc.anikototheme.AnikotoTheme
import keiyoushi.annotation.Source
import keiyoushi.utils.rc4
import java.net.URLEncoder

@Source
abstract class Anikoto :
    AnikotoTheme(
        hosterNames = listOf("HD-1", "HD-2", "VidPlay", "Kiwi-Stream"),
    ) {

    override val detailThumbnailSelector = "div.poster img"

    override fun vrfEncrypt(input: String): String {
        val encrypted = rc4(VRF_KEY, input.toByteArray())
        val encoded = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        return URLEncoder.encode(encoded, "UTF-8")
    }

    companion object {
        private val VRF_KEY = "simple-hash".toByteArray()
    }
}
