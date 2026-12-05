package eu.kanade.tachiyomi.animeextension.en.miruro

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import kotlin.system.exitProcess

/**
 * Springboard that accepts https://miruro.tv/watch/{anilistId}/{slug} intents
 * and redirects them to the main Aniyomi process.
 */
class MiruroUrlActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val mainIntent = Intent().apply {
            action = "eu.kanade.tachiyomi.ANIMESEARCH"
            putExtra("query", intent.data.toString())
            putExtra("filter", packageName)
        }

        try {
            startActivity(mainIntent)
        } catch (_: ActivityNotFoundException) {
        }

        finish()
        exitProcess(0)
    }
}
