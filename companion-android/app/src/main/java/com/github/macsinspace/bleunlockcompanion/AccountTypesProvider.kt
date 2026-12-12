package com.github.macsinspace.bleunlockcompanion

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import org.xmlpull.v1.XmlPullParser

/**
 * Lists every app that can provide each account type (not just the one Android currently
 * uses), for tools/set-device-owner.sh:
 *   adb shell content query --uri content://com.github.macsinspace.bleunlockcompanion.accounttypes
 * Readable only with android.permission.DUMP, which the adb shell has and apps can't get.
 * No account names or data: only type -> package.
 */
class AccountTypesProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val c = MatrixCursor(arrayOf("type", "package"))
        val pm = context!!.packageManager
        // Every service of every app, including non-exported ones (which queryIntentServices
        // leaves out for other apps, while Android's own account list includes them).
        val flags = PackageManager.GET_SERVICES or PackageManager.GET_META_DATA or
            PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS
        val services = pm.getInstalledApplications(PackageManager.MATCH_DISABLED_COMPONENTS).flatMap { app ->
            runCatching { pm.getPackageInfo(app.packageName, flags).services?.toList() }.getOrNull().orEmpty()
        }.filter { it.metaData?.containsKey(ACTION) == true }
        for (si in services) {
            val type = runCatching {
                si.loadXmlMetaData(pm, ACTION)?.use { xml ->
                    while (xml.next() != XmlPullParser.END_DOCUMENT) {
                        if (xml.eventType == XmlPullParser.START_TAG && xml.name == "account-authenticator") {
                            // By attribute id, as Android does (shrunk apps drop attribute names).
                            val res = pm.getResourcesForApplication(si.applicationInfo)
                            val a = res.obtainAttributes(xml, intArrayOf(android.R.attr.accountType))
                            try { return@use a.getString(0) } finally { a.recycle() }
                        }
                    }
                    null
                }
            }.fold({ it ?: "?no-type" }, { "?error ${it.javaClass.simpleName}: ${it.message?.take(80)}" })
            c.addRow(arrayOf(type, si.packageName))
        }
        return c
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    private companion object {
        const val ACTION = "android.accounts.AccountAuthenticator"
    }
}
