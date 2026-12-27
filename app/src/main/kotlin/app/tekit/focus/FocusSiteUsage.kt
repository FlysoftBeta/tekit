package app.tekit.focus

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.util.Log
import app.tekit.AppIdentity
import app.tekit.TekitApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal const val CHROMIUM_PACKAGE = "org.chromium.chrome"
private const val SITE_DATABASE = "digital-wellbeing-sites.db"
private const val MAX_ICON_BYTES = 24 * 1024
private const val MAX_INTERVAL_MS = 2 * MINUTE_MS
private const val SITE_RETENTION_MS = 30 * 24 * 60 * MINUTE_MS
private const val SITE_PROMOTION_MS = 5 * MINUTE_MS

/** Accepts foreground site intervals from the OS-assigned UID of the supported Chromium fork. */
class FocusSiteUsageProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val app = context?.applicationContext as? TekitApplication ?: return response(false)
        if (method != "recordV1" || arg != null || extras == null || !AppIdentity.isMain(app)) return response(false)
        val caller = Binder.getCallingUid()
        if (UserHandle.getUserHandleForUid(caller) != Process.myUserHandle() ||
            !app.packageManager.getPackagesForUid(caller).orEmpty().contentEquals(arrayOf(CHROMIUM_PACKAGE))
        ) return response(false)
        val now = System.currentTimeMillis()
        val accepted = runCatching {
            val snapshot = app.runtime.snapshot
            if (!snapshot.stateLoaded || snapshot.state.notHydrated || !app.focus.records.value.enabled) {
                return response(false)
            }
            val host = extras.getString("host") ?: return response(false)
            val start = extras.getLong("start_ms")
            val end = extras.getLong("end_ms")
            if (!validSiteInterval(host, start, end, now)) return response(false)
            val icon = validPng(extras.getByteArray("icon_png"))
            val since = app.focus.records.value.usageSince
            app.focusSites.record(SiteVisit(host, maxOf(start, since), minOf(end, now)), icon, now)
        }.getOrDefault(false)
        return response(accepted)
    }

    private fun response(accepted: Boolean) = Bundle().apply { putBoolean("accepted", accepted) }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
        sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

internal data class SiteVisit(val host: String, val start: Long, val end: Long)
internal data class BrowserAttribution(val sites: Map<String, Long>, val remainder: Long)

private val SITE_LABEL = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

internal fun validSiteInterval(host: String, start: Long, end: Long, now: Long): Boolean =
    host.length in 1..253 && host.split('.').all { SITE_LABEL.matches(it) } &&
        start >= now - 5 * MINUTE_MS && end <= now + 5_000 && start < minOf(end, now) &&
        end - start <= MAX_INTERVAL_MS

private fun validPng(bytes: ByteArray?): ByteArray? {
    if (bytes == null || bytes.size !in 1..MAX_ICON_BYTES) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    return bytes.takeIf {
        bounds.outMimeType == "image/png" && bounds.outWidth in 1..64 && bounds.outHeight in 1..64
    }
}

/** Site reports partition the measured browser total. Duplicates and overlaps are counted once. */
internal fun attributeBrowser(
    usage: List<AppUse>,
    visits: List<SiteVisit>,
    from: Long,
    until: Long,
): BrowserAttribution {
    val browser = usage.asSequence()
        .filter { it.packageName == CHROMIUM_PACKAGE && overlap(it.start, it.end, from, until) > 0 }
        .sortedBy { it.start }.toList()
    val totals = mutableMapOf<String, Long>()
    var browserIndex = 0
    var attributedUntil = from
    for (visit in visits.sortedWith(compareBy(SiteVisit::start, SiteVisit::end, SiteVisit::host))) {
        val end = minOf(visit.end, until)
        val start = maxOf(visit.start, attributedUntil)
        if (start >= end) continue
        while (browserIndex < browser.size && browser[browserIndex].end <= start) browserIndex++
        while (browserIndex < browser.size && browser[browserIndex].start < end) {
            val foreground = browser[browserIndex]
            val elapsed = overlap(foreground.start, foreground.end, maxOf(start, attributedUntil), end)
            if (elapsed > 0) {
                totals[visit.host] = (totals[visit.host] ?: 0) + elapsed
                attributedUntil = minOf(foreground.end, end)
            }
            if (foreground.end > end) break
            browserIndex++
        }
    }
    val promoted = totals.filterValues { it >= SITE_PROMOTION_MS }
    val total = browser.sumOf { overlap(it.start, it.end, from, until) }
    return BrowserAttribution(promoted, (total - promoted.values.sum()).coerceAtLeast(0))
}

/** Local storage accessed from Binder and the dashboard's IO dispatcher. */
internal class FocusSiteStore(private val context: Context) : SQLiteOpenHelper(context, SITE_DATABASE, null, 1) {
    private val version = MutableStateFlow(0L)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val updates = version.asStateFlow()
    private var pruneAfter = 0L

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE visits (start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, host TEXT NOT NULL, PRIMARY KEY(start_ms, end_ms, host))")
        db.execSQL("CREATE INDEX visits_end ON visits(end_ms)")
        db.execSQL("CREATE TABLE icons (host TEXT PRIMARY KEY, png BLOB NOT NULL)")
        db.execSQL("CREATE TABLE cleared (since_ms INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized
    fun record(visit: SiteVisit, icon: ByteArray?, now: Long): Boolean {
        val db = writableDatabase
        val start = maxOf(visit.start, clearedSince(db))
        if (visit.end <= start) return false
        db.beginTransaction()
        try {
            db.insertWithOnConflict("visits", null, ContentValues().apply {
                put("start_ms", start)
                put("end_ms", visit.end)
                put("host", visit.host)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            if (icon != null) {
                db.insertWithOnConflict("icons", null, ContentValues().apply {
                    put("host", visit.host)
                    put("png", icon)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            if (now >= pruneAfter) {
                db.delete("visits", "end_ms <= ?", arrayOf((now - SITE_RETENTION_MS).toString()))
                db.execSQL("DELETE FROM visits WHERE rowid IN (SELECT rowid FROM visits ORDER BY end_ms DESC LIMIT -1 OFFSET 30000)")
                db.execSQL("DELETE FROM icons WHERE host NOT IN (SELECT DISTINCT host FROM visits)")
                pruneAfter = now + 30 * MINUTE_MS
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        version.value++
        return true
    }

    fun visits(from: Long, until: Long): List<SiteVisit> {
        if (!context.getDatabasePath(SITE_DATABASE).exists()) return emptyList()
        return readableDatabase.rawQuery(
            "SELECT host, start_ms, end_ms FROM visits WHERE end_ms > ? AND start_ms < ?",
            arrayOf(from.toString(), until.toString()),
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) add(SiteVisit(rows.getString(0), rows.getLong(1), rows.getLong(2)))
            }
        }
    }

    fun icon(host: String): ByteArray? = readableDatabase.rawQuery(
        "SELECT png FROM icons WHERE host = ?", arrayOf(host),
    ).use { if (it.moveToFirst()) it.getBlob(0) else null }

    fun clearHistory(now: Long) {
        scope.launch {
            runCatching { clear(now) }.onFailure { Log.w("TekitFocus", "Could not clear site history", it) }
        }
    }

    @Synchronized
    private fun clear(now: Long) {
        val db = writableDatabase
        if (now <= clearedSince(db)) return
        db.beginTransaction()
        try {
            db.delete("visits", "start_ms < ?", arrayOf(now.toString()))
            db.execSQL("DELETE FROM icons WHERE host NOT IN (SELECT DISTINCT host FROM visits)")
            db.delete("cleared", null, null)
            db.insertOrThrow("cleared", null, ContentValues().apply { put("since_ms", now) })
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        version.value++
    }

    private fun clearedSince(db: SQLiteDatabase): Long = db.rawQuery("SELECT since_ms FROM cleared LIMIT 1", null).use {
        if (it.moveToFirst()) it.getLong(0) else 0L
    }
}
