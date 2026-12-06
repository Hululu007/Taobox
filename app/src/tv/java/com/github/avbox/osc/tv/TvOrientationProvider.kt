package com.github.avbox.osc.tv

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ActivityInfo
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.github.avbox.osc.util.AppLog

/**
 * TV 全局横屏适配。
 *
 * 电视版不需要手机版的“小屏锁竖屏”策略（大屏遥控场景应始终跟随设备方向），
 * 而手机版的方向策略在 BaseActivity 里、属于共享代码，不能改。
 * 这里用 ContentProvider 的早启动特性（早于任何 Activity）注册 ActivityLifecycleCallbacks，
 * 在每个 Activity 生命周期回调里强制横屏——完全在 TV 侧实现，不触碰 src/main 任何代码。
 */
class TvOrientationProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        val app = context?.applicationContext as? Application ?: return true
        app.registerActivityLifecycleCallbacks(TvOrientationCallbacks())
        AppLog.i("TV TvOrientationProvider registered")
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}

/** 每个 Activity 起来后强制横屏（FULL_SENSOR：跟随设备方向，含反向）。 */
private class TvOrientationCallbacks : Application.ActivityLifecycleCallbacks {

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        applyLandscape(activity)
    }

    override fun onActivityResumed(activity: Activity) {
        applyLandscape(activity)
    }

    override fun onActivityConfigurationChanged(activity: Activity, newConfig: android.content.res.Configuration) {
        applyLandscape(activity)
    }

    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private fun applyLandscape(activity: Activity) {
        try {
            if (activity.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            }
        } catch (th: Throwable) {
            AppLog.e("TV TvOrientation", th)
        }
    }
}