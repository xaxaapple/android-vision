package dev.kurucan.vision

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import java.util.zip.ZipFile

/**
 * Finds installed VR/MR games and whether the phone has an OpenXR runtime to run them.
 * Vision is not an OpenXR runtime itself: games go full screen through whatever runtime is installed.
 */
object XrGames {
    class Game(val label: String, val component: String)

    private val categories = listOf("com.oculus.intent.category.VR", "org.khronos.openxr.intent.category.IMMERSIVE_HMD")

    fun load(context: Context): List<Game> = runCatching {
        val pm = context.packageManager
        val marked = categories.flatMap { pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(it), 0) }
            .map { it.activityInfo.packageName }.toSet()
        val launchers = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0) +
            categories.flatMap { pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(it), 0) }
        launchers.distinctBy { it.activityInfo.packageName }
            .filter { it.activityInfo.packageName != context.packageName }
            .filter { it.activityInfo.packageName in marked || usesXr(it.activityInfo.applicationInfo.sourceDir, it.activityInfo.applicationInfo.splitSourceDirs) }
            .map { Game(it.loadLabel(pm).toString(), "${it.activityInfo.packageName}/${it.activityInfo.name}") }
            .sortedBy { it.label.lowercase() }
    }.getOrElse {
        Log.w("Vision", "games", it)
        emptyList()
    }

    private fun usesXr(base: String?, splits: Array<String>?) = (listOfNotNull(base) + splits.orEmpty()).any { path ->
        runCatching {
            ZipFile(path).use { zip -> listOf("libopenxr_loader.so", "libvrapi.so").any { zip.getEntry("lib/arm64-v8a/$it") != null } }
        }.getOrDefault(false)
    }

    fun hasRuntime(context: Context): Boolean {
        val pm = context.packageManager
        val broker = runCatching { pm.getPackageInfo("org.khronos.openxr.runtime_broker", 0) }.isSuccess
        return broker || pm.queryIntentServices(Intent("org.khronos.openxr.OpenXRRuntimeService"), PackageManager.MATCH_ALL).isNotEmpty()
    }
}
