package net.ankio.ledger.selfuse.tap

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.util.Base64
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.text.Collator

/**
 * Launchable installed apps for the「指定应用」page of back-tap recognition.
 *
 * Android 11+ package visibility limits what an app can see; the manifest declares a
 * `<queries>` entry for MAIN/LAUNCHER intents, which is exactly the list shown here. No
 * permission is involved. Icons are rendered to small PNG data URLs on demand and cached,
 * because producing one costs a drawable inflation plus a bitmap encode.
 */
object TapApps {
    data class App(val packageName: String, val label: String, val system: Boolean)

    /** Hard upper bound for one listing; phones rarely have more than a few hundred launchable apps. */
    private const val MAX_APPS = 800
    private const val ICON_PX = 96
    private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    private val collator: Collator = Collator.getInstance().apply { strength = Collator.SECONDARY }
    private val icons = object : LruCache<String, String>(64) {}

    fun validPackageName(name: String): Boolean = name.length in 3..255 && PACKAGE_NAME.matches(name)

    /**
     * Every app with a launcher icon except [selfPackage], user-installed apps first and
     * system apps after, each group sorted by label. Best effort: entries whose application
     * info cannot be read are skipped rather than failing the whole list.
     */
    fun launchable(manager: PackageManager, selfPackage: String): List<App> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val packages = runCatching { manager.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
            .mapNotNull { it.activityInfo?.packageName }
            .distinct()
        val apps = ArrayList<App>(packages.size)
        for (name in packages) {
            if (name == selfPackage || apps.size >= MAX_APPS) continue
            val info = runCatching { manager.getApplicationInfo(name, 0) }.getOrNull() ?: continue
            val label = runCatching { manager.getApplicationLabel(info).toString() }.getOrDefault(name)
            val system = info.flags and ApplicationInfo.FLAG_SYSTEM != 0
            apps.add(App(name, label.ifBlank { name }, system))
        }
        apps.sortWith(compareBy<App> { it.system }.thenComparator { a, b -> collator.compare(a.label, b.label) })
        return apps
    }

    /** Application label, or null when the package is not visible / not installed. */
    fun label(manager: PackageManager, packageName: String): String? = runCatching {
        manager.getApplicationLabel(manager.getApplicationInfo(packageName, 0)).toString()
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** Small PNG icon as a data URL, "" while unknown, null when the app cannot be found. */
    fun iconDataUrl(manager: PackageManager, packageName: String): String? {
        if (!validPackageName(packageName)) return null
        icons.get(packageName)?.let { return it }
        val info = runCatching { manager.getApplicationInfo(packageName, 0) }.getOrNull() ?: return null
        val drawable = runCatching { manager.getApplicationIcon(info) }.getOrNull() ?: return null
        val url = encode(drawable)
        if (url != null) icons.put(packageName, url)
        return url ?: ""
    }

    private fun encode(drawable: Drawable): String? = runCatching {
        val size = ICON_PX
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        // Adaptive icons carry their own shape inside the bounds; legacy icons usually ship
        // as a full square with transparency. A light disc behind both keeps the chip even.
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF1F3F5.toInt() }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        val inset = if (drawable is AdaptiveIconDrawable) (size * 0.06f).toInt() else 0
        drawable.setBounds(inset, inset, size - inset, size - inset)
        drawable.draw(canvas)
        val bytes = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)
        bitmap.recycle()
        "data:image/png;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
    }.getOrNull()
}
