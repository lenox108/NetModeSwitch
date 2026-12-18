package com.netmode.switcher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Starts apps without showing them: binds to the app's media browser service, the way a car
 * head unit or a watch wakes a music player. The system starts the app's process and that
 * service; no activity opens and nothing comes on screen. The connection is let go after
 * [HOLD_MS]; the app then lives on like any app in the background, until the system or the
 * firmware unloads it.
 *
 * Only apps with such a service can be started this way: players, podcasts, audiobooks
 * (Spotify, YouTube Music, VK Музыка …). Clones are left out: binding into another user needs
 * a permission the app does not hold.
 */
object BackgroundLaunch {
    /** android.service.media.MediaBrowserService.SERVICE_INTERFACE; the androidx one is the same. */
    const val MEDIA_BROWSER = "android.media.browse.MediaBrowserService"
    private const val HOLD_MS = 30_000L

    /** The app's media browser service, or null when it has none (or is a clone). */
    fun service(context: Context, key: String): ComponentName? {
        if (!AppKey.valid(key) || AppKey.isClone(key)) return null
        return runCatching {
            context.packageManager.queryIntentServices(Intent(MEDIA_BROWSER).setPackage(AppKey.pkg(key)), 0)
                .firstOrNull { it.serviceInfo?.exported == true }?.serviceInfo
                ?.let { ComponentName(it.packageName, it.name) }
        }.getOrNull()
    }

    fun canStart(context: Context, key: String): Boolean = service(context, key) != null

    /** Apps of [keys] that cannot be started without a window. */
    fun unsupported(context: Context, keys: List<String>): List<String> = keys.filter { !canStart(context, it) }

    /** Binds each app's service; returns the keys whose binding the system accepted. */
    fun start(context: Context, keys: List<String>): List<String> {
        val app = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        return keys.filter { key ->
            val c = service(app, key) ?: return@filter false
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
                override fun onServiceDisconnected(name: ComponentName?) = Unit
                // The app refused the client: the process has been started all the same.
                override fun onNullBinding(name: ComponentName?) = Unit
            }
            val bound = runCatching {
                app.bindService(Intent(MEDIA_BROWSER).setComponent(c), conn, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
            if (bound) main.postDelayed({ runCatching { app.unbindService(conn) } }, HOLD_MS)
            else runCatching { app.unbindService(conn) }
            bound
        }
    }
}
