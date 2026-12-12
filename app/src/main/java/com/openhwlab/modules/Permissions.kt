package com.openhwlab.modules

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Permission check that also works on API 21/22 (old 1 GB tablets), where
 * Context.checkSelfPermission() does not exist yet. Permissions were install-time
 * granted there, so fall back to PackageManager's check.
 */
internal fun hasPermission(context: Context, permission: String?): Boolean {
    if (permission == null) return true
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    } else {
        context.packageManager.checkPermission(permission, context.packageName) ==
            PackageManager.PERMISSION_GRANTED
    }
}
