package org.lineageos.pcwayland

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemProperties
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.ViewConfiguration
import android.view.WindowManager
import org.lineageos.pcwayland.core.AndroidSettings
import org.lineageos.pcwayland.core.AudioOutFormat
import org.lineageos.pcwayland.core.Bridge
import org.lineageos.pcwayland.core.ClientDensity
import org.lineageos.pcwayland.core.OpenRequest

/**
 * Keeps the compositor serving /data/misc/pc-wayland/<user>/wayland-0 while the user is logged in, sends
 * it the keyboard layout and the density, plays and records the containers' sound pipes next to it
 * ([AudioHub]), sends Android's settings to the containers ([SettingsSync]), opens in Android
 * what their xdg-open writes into the open FIFO, serves their bridge to Android (BRIDGE.md: notifications, the portal,
 * screen readers and audio devices),
 * and keeps the launcher's Linux apps up to date.
 */
class CompositorService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var isInForeground = false
    private val app get() = application as WaylandApp
    private val shortcutThread = HandlerThread("shortcuts").apply { start() }
    private val shortcutHandler = Handler(shortcutThread.looper)
    private val shortcutSync by lazy { ShortcutSync(this) }
    private val audio by lazy { AudioHub(this, audioDir(), app.audio) }
    private val settingsSync by lazy { SettingsSync(this) }
    private val displays by lazy { DisplaySync(this) }
    private val titleBars by lazy { TitleBarSync(this, main) }
    private val openRequests by lazy { OpenRequests(this, OpenRequest.fifoPath(SOCKET_ROOT, userId())) }
    private val bridge by lazy {
        LinuxBridgeService(Bridge.socketPath(SOCKET_ROOT, userId()), userId(), listOf(app.notifications, app.portal, app.a11y, app.mpris, app.audio, app.camera)) {
            wakeAppWatch()
        }
    }
    private val syncRunnable = Runnable { syncShortcuts() }

    // The daemon's watch_apps: each change is handed to the shortcut thread and looked at at once there (several
    // queued at once make one look).
    private val appEvents = AppEvents(object : AppEvents.Listener {
        override fun onWatching() = onShortcutThread { shortcutSync.onWatching() }
        override fun onAppsChanged(container: String) = onShortcutThread { shortcutSync.onAppsChanged(container) }
        override fun onWatchEnded() = onShortcutThread { shortcutSync.onWatchEnded() }
    })

    override fun onCreate() {
        super.onCreate()
        instance = this
        appWatchWaker = { shortcutHandler.removeCallbacks(syncRunnable); shortcutHandler.post(syncRunnable) }
        tryStart()
        shortcutHandler.post(syncRunnable)
        appEvents.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isServing) NativeCompositor.nativeSetDensity(ClientDensity.of(resources.displayMetrics.density))
        settingsSync.onConfigurationChanged()
        app.portal.onConfigurationChanged()
    }

    override fun onDestroy() {
        instance = null
        appWatchWaker = null
        appEvents.stop()
        main.removeCallbacksAndMessages(null)
        shortcutHandler.removeCallbacksAndMessages(null)
        shortcutThread.quitSafely()
        audio.stop()
        settingsSync.stop()
        displays.stop()
        titleBars.stop()
        openRequests.stop()
        bridge.stop()
        app.audio.stop()
        app.keyboards.stop()
        super.onDestroy()
    }

    // Foreground while a Linux window exists, so Android does not kill the compositor under memory pressure
    // (every Linux window would close). A system uid may enter the foreground from the background.
    private fun applyForeground(isForeground: Boolean) {
        if (isForeground == isInForeground) return
        isInForeground = isForeground
        if (isForeground) startInForeground() else stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun startInForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        val title = getString(R.string.compositor_channel)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_MIN))
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    // pc-containerd makes the socket folder when this user's system uid connects: connect, then serve.
    // The FIFOs and the bridge go in the same folder, once it exists.
    private fun tryStart() {
        if (app.ensureCompositor()) return startFifos()
        Thread {
            DaemonConnection.withClient { it.containers() }
            main.post { if (app.ensureCompositor()) startFifos() else main.postDelayed(::tryStart, RETRY_MS) }
        }.start()
    }

    private fun startFifos() {
        audio.start()
        displays.start()
        titleBars.start()
        settingsSync.start()
        openRequests.start()
        bridge.start()
    }

    // On the shortcut thread: the next look is scheduled after this one ends, so looks never overlap. While no
    // container runs there is none until wakeAppWatch.
    private fun syncShortcuts() {
        shortcutSync.poll()?.let { shortcutHandler.postDelayed(syncRunnable, it) }
    }

    private fun onShortcutThread(change: () -> Unit) {
        shortcutHandler.post {
            change()
            shortcutHandler.removeCallbacks(syncRunnable)
            shortcutHandler.post(syncRunnable)
        }
    }

    companion object {
        private const val TAG = "PcWayland"
        private const val SOCKET_ROOT = "/data/misc/pc-wayland"
        private const val RETRY_MS = 5_000L
        private const val CHANNEL = "compositor"
        private const val NOTIFICATION_ID = 1

        // The render node of the GPU that drives the panel or the screen, set by pc-gpu-power.sh (device/pc/pc_x86_64):
        // the linux-dmabuf main device, so Linux apps draw on the GPU Android shows them with. Without it, the first
        // renderD* in /dev/dri, which on a hybrid laptop can be the NVIDIA card (#730). Empty when unset: that first one.
        private const val PROP_RENDER_NODE = "vendor.pc.gpu.render_node"

        private var instance: CompositorService? = null

        /** Main thread: the foreground notification shows while a Linux window is open (WindowHub). */
        fun updateForeground(hasWindows: Boolean) {
            instance?.applyForeground(hasWindows)
        }

        @Volatile
        var isServing = false
            private set

        @Volatile
        private var appWatchWaker: (() -> Unit)? = null

        /**
         * A container may have started (a session said hello on the bridge, or a launch started one): the launcher's
         * Linux apps are looked at now and followed while a container runs.
         */
        fun wakeAppWatch() {
            appWatchWaker?.invoke()
        }

        fun userId() = Process.myUid() / 100_000

        /** The containers' sound pipes, next to the Wayland socket. */
        fun audioDir() = AudioOutFormat.dirPath(SOCKET_ROOT, userId())

        /** HSUM's user 0 is the login screen: nobody runs Linux apps there. */
        fun isForThisUser() = !(UserManager.isHeadlessSystemUserMode() && userId() == 0)

        /** Starts serving once; false while the socket folder cannot be used. */
        @Synchronized
        fun startCompositor(context: Context): Boolean {
            if (isServing) return true
            val metrics = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            val density = ClientDensity.of(context.resources.displayMetrics.density)
            val error = NativeCompositor.nativeStart(
                SOCKET_ROOT, userId(), density, metrics.width(), metrics.height(),
                ((display?.refreshRate ?: 60f) * 1000).toInt(), SystemProperties.get(PROP_RENDER_NODE),
                readRepeatRate(context), readRepeatDelay(context),
            )
            if (error != null) Log.w(TAG, "compositor: $error")
            isServing = error == null
            return isServing
        }

        /** Android's keyboard repeat changed (SettingsSync): the clients hear the new rate and delay at once. */
        fun applyKeyRepeat(context: Context) {
            if (!isServing) return
            NativeCompositor.nativeSetKeyRepeat(readRepeatRate(context), readRepeatDelay(context))
        }

        // Android's keyboard repeat (Settings > Keyboard): when the compositor starts, and on every change.
        private fun readRepeatRate(context: Context): Int {
            val resolver = context.contentResolver
            return AndroidSettings.keyRepeatRateOf(
                Settings.Secure.getInt(resolver, KEY_REPEAT_ENABLED, 1) != 0,
                Settings.Secure.getInt(resolver, KEY_REPEAT_DELAY, ViewConfiguration.getKeyRepeatDelay()),
            )
        }

        private fun readRepeatDelay(context: Context): Int =
            Settings.Secure.getInt(context.contentResolver, KEY_REPEAT_TIMEOUT, ViewConfiguration.getKeyRepeatTimeout())

        /** Settings.Secure's names (hidden). */
        private const val KEY_REPEAT_ENABLED = "key_repeat_enabled"
        private const val KEY_REPEAT_TIMEOUT = "key_repeat_timeout"
        private const val KEY_REPEAT_DELAY = "key_repeat_delay"

        /** What SettingsSync watches to call [applyKeyRepeat]. */
        val KEY_REPEAT_SETTINGS = listOf(KEY_REPEAT_ENABLED, KEY_REPEAT_TIMEOUT, KEY_REPEAT_DELAY)
    }
}
