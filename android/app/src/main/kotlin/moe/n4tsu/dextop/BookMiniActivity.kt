package moe.n4tsu.dextop

import android.app.Activity
import android.appwidget.AppWidgetProviderInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.PopupWindow
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import java.util.concurrent.Executors
import moe.n4tsu.dextop.plasma.BookChrome
import moe.n4tsu.dextop.plasma.BookHost
import moe.n4tsu.dextop.plasma.BookStore
import moe.n4tsu.dextop.plasma.BookUi
import moe.n4tsu.dextop.plasma.NotificationCenter
import moe.n4tsu.dextop.plasma.DextopNotification
import moe.n4tsu.dextop.plasma.DextopNotificationListener
import moe.n4tsu.dextop.plasma.Glyph
import moe.n4tsu.dextop.plasma.LauncherHost
import moe.n4tsu.dextop.plasma.LeaveAction
import moe.n4tsu.dextop.plasma.ManagedWindow
import moe.n4tsu.dextop.plasma.MenuItem
import moe.n4tsu.dextop.plasma.PanelHost
import moe.n4tsu.dextop.plasma.PanelTask
import moe.n4tsu.dextop.plasma.PlasmaApp
import moe.n4tsu.dextop.plasma.PlasmaAppRepository
import moe.n4tsu.dextop.plasma.PlasmaSettings
import moe.n4tsu.dextop.plasma.PlasmaSystemControls
import moe.n4tsu.dextop.plasma.PlasmaTheme
import moe.n4tsu.dextop.plasma.TrayItem
import moe.n4tsu.dextop.plasma.TrayState

/**
 * Dextop Book mini: the Book desktop as a standalone Android launcher. The activity
 * fills the host interfaces of [BookUi] with plain Android APIs, so the desktop,
 * taskbar, launcher, shortcuts and widgets work without a Dextop display session.
 */
internal class BookMiniActivity : Activity(), PanelHost, LauncherHost, BookHost, BookChrome {

    private lateinit var root: FrameLayout
    private lateinit var ui: BookUi
    private lateinit var appRepository: PlasmaAppRepository
    private lateinit var systemControls: PlasmaSystemControls
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "DextopBookMini") }
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private var menuPopup: PopupWindow? = null
    private var panelPopup: PopupWindow? = null
    @Volatile private var trayNetwork: PlasmaSystemControls.NetworkStatus? = null
    @Volatile private var trayPower: PlasmaSystemControls.PowerStatus? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        root = FrameLayout(this)
        val windowsLayer = View(this)
        root.addView(windowsLayer)
        setContentView(root)
        appRepository = PlasmaAppRepository(this)
        appRepository.refresh { runOnUiThread { ui.refresh() } }
        systemControls = PlasmaSystemControls(this) { null }
        ui = BookUi(this, this, this, this, this, display.displayId)
        ui.install(root, 0, windowsLayer)
        refreshTray()
    }

    override fun onDestroy() {
        ui.destroy()
        executor.shutdown()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        ui.place(Rect(0, 0, root.width, root.height))
        ui.refresh()
    }

    private fun launchApp(packageName: String) {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivity(intent)
    }

    private fun csv(key: String) = prefs.getString(key, null).orEmpty()
        .split(',').filter { it.isNotBlank() }

    private fun editCsv(key: String, transform: (MutableList<String>) -> Unit) {
        val list = csv(key).toMutableList()
        transform(list)
        prefs.edit().putString(key, list.joinToString(",")).apply()
    }

    private fun dismissPopups() {
        menuPopup?.dismiss(); menuPopup = null
        panelPopup?.dismiss(); panelPopup = null
    }

    private fun showPopup(content: View, anchor: RectF, width: Int, onDismiss: () -> Unit) {
        dismissPopups()
        // Compose content inside a PopupWindow has no view tree of its own: lend it
        // this root's owners, or Compose crashes on attach.
        val wrapper = FrameLayout(this)
        wrapper.setViewTreeLifecycleOwner(root.findViewTreeLifecycleOwner())
        wrapper.setViewTreeSavedStateRegistryOwner(root.findViewTreeSavedStateRegistryOwner())
        wrapper.setViewTreeViewModelStoreOwner(root.findViewTreeViewModelStoreOwner())
        wrapper.addView(content)
        val popup = PopupWindow(wrapper, width, WindowManager.LayoutParams.WRAP_CONTENT, true)
        popup.isOutsideTouchable = true
        popup.setBackgroundDrawable(null)
        popup.elevation = 12f
        popup.setOnDismissListener { onDismiss() }
        popup.showAtLocation(root, Gravity.TOP or Gravity.START, anchor.left.toInt(), anchor.bottom.toInt())
    }

    // region BookChrome

    override fun openBookPanel(kind: String, anchor: RectF) {
        val content = ui.panelView(kind)
        if (content == null) {
            openBookSettings()
            return
        }
        if (panelPopup?.isShowing == true) {
            dismissPopups()
            return
        }
        showPopup(content, anchor, root.width.coerceAtMost((520 * resources.displayMetrics.density).toInt())) {
            panelPopup = null
            ui.openPanel = null
        }
        ui.openPanel = kind
    }

    override fun primaryArea() = Rect(0, 0, root.width, root.height)
    override fun dockCovered() = false
    override fun notifications(): List<DextopNotification> = NotificationCenter.all()
    override fun setBookFocus(wanted: Boolean) = Unit
    override fun grantWidgetBinding() = Unit

    override fun installedContainer(): String? = null
    override fun desktopContainer(): String? = null
    override fun linuxDesktop(script: String, onDone: (String?) -> Unit) = onDone(null)
    override fun openLinuxDesktopItem(name: String) = Unit
    override fun log(message: String) {
        Log.i("BookMini", message)
    }

    // endregion

    // region BookHost

    override val controls: PlasmaSystemControls get() = systemControls
    override fun background(work: () -> Unit) = executor.execute { runCatching(work).onFailure { log("Book: ${it.message}") } }
    override fun openBookSettings(page: String?) = ui.openWindow("settings", page)
    override fun openWidgetGallery() = ui.openWindow("widgets")
    override fun openSystemSettings(intent: Intent) {
        dismissPopups()
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    override fun closePanel() = dismissPopups()
    override fun launch(packageName: String) = launchApp(packageName)
    override fun leave(action: LeaveAction) {
        if (action == LeaveAction.LOGOUT || action == LeaveAction.SHOW_DIALOG) moveTaskToBack(true)
    }
    override fun settings(): PlasmaSettings = PlasmaSettings.load(this)
    override fun applySettings(next: PlasmaSettings) {
        next.save(this)
        ui.recolor()
    }
    override fun refreshTray() {
        executor.execute {
            val network = runCatching { systemControls.networkStatus() }.getOrNull()
            val power = runCatching { systemControls.powerStatus() }.getOrNull()
            trayNetwork = network
            trayPower = power
            runOnUiThread { if (!isDestroyed) ui.refresh() }
        }
    }
    override fun apps(): List<PlasmaApp> = appRepository.apps
    override fun appInfo(packageName: String) = openAppInfo(packageName)
    override fun pinnedApps(): List<PanelTask> = panelEntries().filter { it.pinned }
    override fun isPinned(packageName: String) = packageName in csv("pinned")
    override fun setPinned(packageName: String, pinned: Boolean) {
        editCsv("pinned") { list ->
            list.remove(packageName)
            if (pinned) list += packageName
        }
    }
    override fun openNotification(item: DextopNotification) {
        dismissPopups()
        runCatching { DextopNotificationListener.contentIntent(item.key)?.send() }
    }
    override fun dismissNotification(item: DextopNotification) {
        NotificationCenter.remove(item.key)
        runCatching { DextopNotificationListener.cancel(item.key) }
    }

    // endregion

    // region PanelHost

    override val palette get() = PlasmaTheme.breezeDark
    override val settings: PlasmaSettings get() = PlasmaSettings.load(this)
    override fun panelEntries(): List<PanelTask> {
        val pinned = csv("pinned")
        return pinned.map { packageName ->
            val app = appRepository.apps.firstOrNull { it.packageName == packageName }
            PanelTask(packageName, app?.label ?: packageName, app?.icon, emptyList<ManagedWindow>(), true, false)
        }
    }
    override fun currentDesktop() = 0
    override fun desktopCount() = 1
    override fun pagerWindows(desktop: Int): List<Pair<Rect, Boolean>> = emptyList()
    override fun displaySize() = root.width to root.height
    override fun tray(): TrayState {
        val audio = getSystemService(AudioManager::class.java)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val battery = getSystemService(BatteryManager::class.java)
        val level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = battery.isCharging
        val network = trayNetwork
        val wifi = network?.transport == PlasmaSystemControls.Transport.WIFI
        val cellular = network?.transport == PlasmaSystemControls.Transport.CELLULAR
        return TrayState(
            volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC) / max.toFloat(),
            muted = audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0,
            battery = (level.takeIf { it > 0 } ?: 100) / 100f,
            charging = charging,
            networkConnected = network?.internet == true,
            networkGlyph = when {
                network == null -> Glyph.NETWORK
                network.airplaneMode -> Glyph.AIRPLANE
                wifi -> Glyph.WIFI
                cellular -> Glyph.CELLULAR
                else -> Glyph.NETWORK
            },
            networkLevel = network?.wifiLevel ?: network?.cellularLevel ?: 1f,
            batterySaver = false,
            cellularVisible = cellular,
            cellularLevel = network?.cellularLevel ?: 0f,
            cellularNoService = cellular && (network?.cellularLevel ?: 0f) <= 0f,
            cellularType = null,
            wifiConnected = wifi,
        )
    }
    override fun onLauncherClicked(anchor: RectF) {
        ui.launcherOpen = true
    }
    override fun onTaskClicked(entry: PanelTask, anchor: RectF) = launchApp(entry.packageName)
    override fun onTaskMiddleClicked(entry: PanelTask) = Unit
    override fun onTaskContextMenu(entry: PanelTask, anchor: RectF) = Unit
    override fun onTaskHover(entry: PanelTask?, anchor: RectF?) = Unit
    override fun onDesktopClicked(index: Int) = Unit
    override fun onDesktopScroll(delta: Int) = Unit
    override fun onTrayClicked(item: TrayItem, anchor: RectF) {
        if (item == TrayItem.VOLUME) openBookPanel("quick", anchor) else openBookPanel("tray", anchor)
    }
    override fun onClockClicked(anchor: RectF) = openBookPanel("clock", anchor)
    override fun onShowDesktopClicked() {
        moveTaskToBack(true)
    }
    override fun onPanelContextMenu(rawX: Float, rawY: Float) = Unit

    // endregion

    // region LauncherHost

    override fun favorites(): List<String> = csv("favorites")
    override fun recent(): List<String> = csv("recent")
    override fun isFavorite(packageName: String) = packageName in csv("favorites")
    override fun setFavorite(packageName: String, favorite: Boolean) {
        editCsv("favorites") { list ->
            list.remove(packageName)
            if (favorite) list += packageName
        }
    }
    override fun openAppInfo(packageName: String) {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(android.net.Uri.fromParts("package", packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    override fun showMenu(items: List<MenuItem>, rawX: Float, rawY: Float) {
        val content = ui.menuView(items) { dismissPopups() }
        showPopup(content, RectF(rawX, rawY, rawX, rawY),
            (260 * resources.displayMetrics.density).toInt()) { menuPopup = null }
    }
    override fun dismissPopup() = dismissPopups()
    override fun openDesktopSettings() = ui.openWindow("settings")
    override fun copyToClipboard(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Dextop", text))
    }

    // endregion

    companion object {
        private const val PREFS = "dextop_plasma"
    }
}
