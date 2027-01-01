package com.kaushalya.interrupter.evidence

import android.content.Context
import com.kaushalya.interrupter.MainActivity

/** Brings the existing TV task back if Android left the launcher in front. */
fun restoreTvTaskIfPresent(context: Context, logTag: String): Boolean {
    val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
    val task = manager.appTasks.firstOrNull {
        val info = it.taskInfo
        info?.baseActivity?.className == MainActivity::class.java.name ||
            info?.topActivity?.className == MainActivity::class.java.name
    } ?: return false
    android.util.Log.w(logTag, "Restoring the existing TV activity")
    task.moveToFront()
    return true
}
