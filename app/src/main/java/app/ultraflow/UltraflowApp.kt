package app.ultraflow

import android.app.Application
import android.util.Log

/** Loads the effect catalogue before any screen opens. */
class UltraflowApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val files = assets.list("effects").orEmpty().filter { it.endsWith(".xml") }.associateWith { name ->
            assets.open("effects/$name").bufferedReader().use { it.readText() }
        }
        EffectsLibrary.load(files) { file, e -> Log.e("Ultraflow", "Skipped effect $file", e) }
    }
}
