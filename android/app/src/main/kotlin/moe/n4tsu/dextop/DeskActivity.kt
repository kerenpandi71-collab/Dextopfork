package moe.n4tsu.dextop

import android.app.Activity
import android.app.AlertDialog
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import rikka.shizuku.Shizuku

/**
 * Dextop Desk: a standalone "second phone" desktop. A trusted virtual display
 * (system decorations, like the Extendroid model) hosts launched applications
 * while this activity renders a Mac-style desktop on the phone screen: a menu
 * bar, a column of desktop icons and a dock. Launching an app mirrors the
 * virtual display into a fullscreen SurfaceView; returning to the desktop
 * detaches the surface but keeps every app running on the display.
 */
internal class DeskActivity : Activity(), SurfaceHolder.Callback {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }
    private val privileged by lazy { PrivilegedAccess(TAG) }
    private val dispatcher by lazy { InputDispatcher(privileged) }

    private lateinit var root: FrameLayout
    private lateinit var wallpaper: WallpaperView
    private lateinit var surfaceView: SurfaceView
    private lateinit var keySink: EditText
    private lateinit var chrome: LinearLayout
    private lateinit var clockView: TextView
    private lateinit var batteryView: TextView
    private lateinit var homeHandle: TextView
    private lateinit var iconsColumn: LinearLayout
    private lateinit var dock: LinearLayout

    private var displayId: Int = -1
    private var attachment: MirrorAttachment? = null
    private var creating = false
    private var surfaceReady = false
    private var appMode = false
    private var contentWidth = 1280
    private var contentHeight = 720
    private var contentDensity = 240

    private val clockTicker = object : Runnable {
        override fun run() {
            if (::clockView.isInitialized) {
                val now = Date()
                clockView.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(now)
            }
            mainHandler.postDelayed(this, 15_000L)
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level >= 0 && ::batteryView.isInitialized) {
                batteryView.text = (level * 100 / scale.coerceAtLeast(1)).toString() + "%"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS

        val metrics = resources.displayMetrics
        contentWidth = metrics.widthPixels.coerceAtLeast(1280)
        contentHeight = metrics.heightPixels.coerceAtLeast(720)
        contentDensity = (160 + metrics.densityDpi / 160f * 24).toInt().coerceIn(160, 320)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        wallpaper = WallpaperView(this)
        root.addView(
            wallpaper,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@DeskActivity)
            holder.setFixedSize(contentWidth, contentHeight)
            visibility = View.GONE
            setOnTouchListener { _, event -> forwardMotion(event) }
        }
        root.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        keySink = EditText(this).apply {
            alpha = 0f
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = FrameLayout.LayoutParams(1, 1)
        }
        root.addView(keySink)

        chrome = buildChrome()
        root.addView(
            chrome,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        homeHandle = TextView(this).apply {
            text = "⌂"
            setTextColor(0xE6FFFFFF.toInt())
            textSize = 20f
            gravity = Gravity.CENTER
            background = roundRect(0x991B1B22, 24f)
            visibility = View.GONE
            setOnClickListener { backToDesktop() }
        }
        root.addView(
            homeHandle,
            FrameLayout.LayoutParams(dp(52), dp(44), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = dp(10) }
        )

        setContentView(root)
        hideSystemBars()
        val battery = registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        if (level >= 0) batteryView.text = (level * 100 / scale.coerceAtLeast(1)).toString() + "%"
        Shizuku.addRequestPermissionResultListener { _, grantResult ->
            mainHandler.post {
                if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED && surfaceReady) {
                    ensureDisplay()
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        mainHandler.post(clockTicker)
        if (appMode && displayId >= 0 && surfaceReady && attachment != null) {
            executor.execute { attachSurface(surfaceView.holder.surface) }
        }
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(clockTicker)
        val attached = attachment
        if (displayId >= 0 && attached != null) executor.execute { attached.detach() }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(batteryReceiver) }
        executor.execute {
            attachment?.release()
            attachment = null
        }
        executor.shutdown()
    }

    // ------------------------------------------------------------- surface

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        executor.execute { ensureDisplay() }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        val attached = attachment
        if (displayId >= 0 && attached != null) executor.execute { attached.detach() }
    }

    /** Runs on the executor; returns the display id or -1. */
    private fun ensureDisplay(): Int {
        if (creating) return -1
        if (!privileged.isAvailable()) {
            runCatching { Shizuku.requestPermission(REQUEST_CODE) }
            return -1
        }
        if (displayId >= 0) {
            if (appMode && surfaceReady) attachSurface(surfaceView.holder.surface)
            return displayId
        }
        creating = true
        runCatching {
            val platform = VirtualDisplayPlatform.inspect()
            val service = privileged.service("display", VirtualDisplayPlatform.MANAGER_INTERFACE)
            val owned = platform.openOwned(
                this,
                service,
                surfaceView.holder.surface,
                contentWidth,
                contentHeight,
                contentDensity,
                decorations = true,
                publicDisplay = true,
                name = "Dextop Desk"
            )
            displayId = owned.displayId
            attachment = owned.attachment
        }.onSuccess {
            creating = false
            return displayId
        }.onFailure { error ->
            creating = false
            mainHandler.post {
                Toast.makeText(
                    this,
                    localText("uiTheVirtualDisplayRequestWasDeclined") + ": " +
                        (error.message ?: error.javaClass.simpleName),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        return -1
    }

    private fun attachSurface(surface: Surface?) {
        val attached = attachment ?: return
        if (surface == null || !surface.isValid) return
        attached.update(
            MirrorAttachRequest(
                displayId = displayId,
                host = null,
                destinationSurface = surface,
                hostWidth = contentWidth,
                hostHeight = contentHeight,
                contentWidth = contentWidth,
                contentHeight = contentHeight,
                contentDensity = contentDensity
            )
        )
    }

    // ------------------------------------------------------------ desktop UI

    private fun buildChrome(): LinearLayout {
        val chrome = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chrome.addView(buildMenuBar())
        iconsColumn = buildIconsColumn()
        chrome.addView(
            iconsColumn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(18), dp(10), 0, 0) }
        )
        chrome.addView(
            FrameLayout(this),
            LinearLayout.LayoutParams(0, 0, 1f)
        )
        dock = buildDock()
        val dockWrap = FrameLayout(this)
        dockWrap.addView(
            dock,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(14) }
        )
        chrome.addView(
            dockWrap,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        return chrome
    }

    private fun buildMenuBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xD9101014.toInt())
            setPadding(dp(14), 0, dp(6), 0)
        }
        bar.addView(TextView(this).apply {
            text = localText("uiFinder")
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        })
        bar.addView(TextView(this).apply {
            text = "   "
            textSize = 13f
        })
        clockView = TextView(this).apply {
            setTextColor(0xFFE0E0E0.toInt())
            textSize = 13f
        }
        bar.addView(clockView)
        bar.addView(FrameLayout(this), LinearLayout.LayoutParams(0, 1, 1f))
        bar.addView(TextView(this).apply {
            text = localText("uiWeatherJakarta")
            setTextColor(0xFFE0E0E0.toInt())
            textSize = 13f
        })
        bar.addView(space(dp(12)))
        batteryView = TextView(this).apply {
            setTextColor(0xFFE0E0E0.toInt())
            textSize = 13f
        }
        bar.addView(batteryView)
        bar.addView(space(dp(4)))
        bar.addView(menuButton("⌨") { toggleKeyboard() })
        bar.addView(menuButton("⏻") { confirmExit() })
        return bar
    }

    private fun menuButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(0xFFE0E0E0.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onClick() }
        }
    }

    private fun space(width: Int): View {
        return View(this).apply { layoutParams = LinearLayout.LayoutParams(width, 1) }
    }

    private data class DeskIcon(val labelKey: String, val icon: () -> android.graphics.drawable.Drawable?, val action: () -> Unit)

    private fun buildIconsColumn(): LinearLayout {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val icons = listOf(
            DeskIcon("uiThisPC", { appIcon("com.google.android.documentsui") }, { launchResolved(
                listOf("com.google.android.documentsui", "com.android.documentsui"),
                Intent(ACTION_VIEW).setDataAndType(
                    android.provider.DocumentsContract.buildRootsUri("com.android.externalstorage.documents"),
                    "vnd.android.document/directory"
                )
            ) }),
            DeskIcon("uiRecycleBin", { drawable(android.R.drawable.ic_delete) }, {
                Toast.makeText(this, localText("uiRecycleBinIsEmpty"), Toast.LENGTH_SHORT).show()
            }),
            DeskIcon("uiGoogleChrome", { appIcon("com.android.chrome") }, { launchResolved(
                listOf("com.android.chrome"),
                Intent(ACTION_VIEW).setData(android.net.Uri.parse("http://example.com"))
            ) }),
            DeskIcon("uiYouTube", { appIcon("com.google.android.youtube") }, { launchResolved(
                listOf("com.google.android.youtube", "com.google.android.apps.youtube.app"),
                null
            ) }),
            DeskIcon("uiDiscord", { appIcon("com.discord") }, { launchResolved(listOf("com.discord"), null) }),
            DeskIcon("uiFileManager", { appIcon("com.android.filemanager") ?: drawable(android.R.drawable.ic_menu_save) }, {
                launchResolved(
                    listOf(
                        "com.android.filemanager",
                        "com.sec.android.app.myfiles",
                        "com.hecorat.screenrecorder.free",
                        "com.google.android.documentsui"
                    ),
                    null
                )
            }),
        )
        icons.forEach { entry ->
            column.addView(deskIconView(entry))
        }
        return column
    }

    private fun deskIconView(entry: DeskIcon): View {
        val item = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(6), dp(6), dp(10))
            isClickable = true
            isFocusable = true
        }
        val icon = ImageView(this).apply {
            setImageDrawable(entry.icon())
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            background = roundRect(0x22FFFFFF, 10f)
            clipToOutline = true
        }
        val label = TextView(this).apply {
            text = localText(entry.labelKey)
            setTextColor(Color.WHITE)
            textSize = 11f
            gravity = Gravity.CENTER
            maxWidth = dp(72)
            setShadowLayer(4f, 0f, 2f, 0xCC000000.toInt())
        }
        item.addView(icon)
        item.addView(
            label,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(3) }
        )
        item.setOnClickListener { entry.action() }
        return item
    }

    private fun buildDock(): LinearLayout {
        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundRect(0x991B1B22, 22f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        fun dockIcon(drawable: android.graphics.drawable.Drawable?, action: () -> Unit) {
            val view = ImageView(this).apply {
                setImageDrawable(drawable)
                layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply { setMargins(dp(7), 0, dp(7), 0) }
                isClickable = true
            }
            view.setOnClickListener { action() }
            dock.addView(view)
        }
        dockIcon(getApplicationIcon()) { showAppPicker() }
        dockIcon(appIcon("com.android.browser") ?: drawable(android.R.drawable.ic_menu_compass)) {
            launchResolved(emptyList(), Intent(ACTION_VIEW).setData(android.net.Uri.parse("http://example.com")))
        }
        dockIcon(appIcon("com.android.vending")) { launchResolved(listOf("com.android.vending"), null) }
        dockIcon(
            appIcon("com.google.android.apps.photos")
                ?: appIcon("com.sec.android.gallery3d")
                ?: drawable(android.R.drawable.ic_menu_gallery)
        ) { launchResolved(listOf("com.google.android.apps.photos", "com.sec.android.gallery3d"), null) }
        dockIcon(
            appIcon("com.sec.android.app.camera")
                ?: appIcon("com.android.camera2")
                ?: drawable(android.R.drawable.ic_menu_camera)
        ) { launchCamera() }
        dockIcon(
            appIcon("com.android.settings") ?: drawable(android.R.drawable.ic_menu_manage)
        ) { launchResolved(listOf("com.android.settings"), null) }
        return dock
    }

    private fun getApplicationIcon(): android.graphics.drawable.Drawable? {
        return runCatching { packageManager.getApplicationIcon(packageName) }.getOrNull()
    }

    private fun appIcon(packageName: String): android.graphics.drawable.Drawable? {
        return runCatching { packageManager.getApplicationIcon(packageName) }.getOrNull()
    }

    private fun drawable(resId: Int): android.graphics.drawable.Drawable? {
        return runCatching { getDrawable(resId) }.getOrNull()
    }

    // ------------------------------------------------------------- actions

    private fun launchResolved(preferredPackages: List<String>, fallback: Intent?) {
        for (packageName in preferredPackages) {
            if (packageManager.getLaunchIntentForPackage(packageName) != null) {
                launch(ComponentName(packageName, packageManager
                    .getLaunchIntentForPackage(packageName)!!.component!!.className))
                return
            }
        }
        if (fallback != null) {
            val resolve = fallback.resolveActivity(packageManager)
            if (resolve != null) {
                launch(resolve)
                return
            }
        }
        Toast.makeText(this, localText("uiNotInstalled"), Toast.LENGTH_SHORT).show()
    }

    private fun launchCamera() {
        val candidates = packageManager.queryIntentActivities(
            Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA), 0
        ) + packageManager.queryIntentActivities(
            Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE), 0
        )
        val first = candidates.firstOrNull()
        if (first != null) {
            launch(ComponentName(first.activityInfo.packageName, first.activityInfo.name))
        } else {
            Toast.makeText(this, localText("uiNotInstalled"), Toast.LENGTH_SHORT).show()
        }
    }

    private fun launch(component: ComponentName) {
        if (!privileged.isAvailable()) {
            Toast.makeText(this, localText("uiDextopSAccessIsNotReadyInstallShizukuAndStartIt"), Toast.LENGTH_LONG).show()
            return
        }
        enterAppMode()
        executor.execute {
            val id = ensureDisplay()
            if (id < 0) {
                mainHandler.post { backToDesktop() }
                return@execute
            }
            val intent = Intent(Intent.ACTION_MAIN)
                .setComponent(component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val options = ActivityOptions.makeBasic()
            options.launchDisplayId = id
            runCatching {
                ActivityOptions::class.java.getMethod(
                    "setLaunchWindowingMode",
                    Int::class.javaPrimitiveType
                ).invoke(options, 5)
            }
            val started = runCatching { startActivity(intent, options.toBundle()) }
            if (started.isFailure) {
                privileged.execute(
                    "am", "start", "--display", id.toString(),
                    "-n", component.flattenToString(),
                    "-f", "0x10000000"
                )
            }
        }
    }

    private fun showAppPicker() {
        if (displayId < 0) return
        val launchables = packageManager.queryIntentActivities(
            Intent(ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        )
            .filter { it.activityInfo.packageName != packageName }
            .sortedBy { it.loadLabel(packageManager).toString().lowercase() }
        if (launchables.isEmpty()) return
        val grid = GridLayout(this).apply {
            columnCount = 4
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val dialogRef = arrayOfNulls<AlertDialog>(1)
        launchables.forEach { info ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(8), dp(8), dp(8), dp(8))
                isClickable = true
            }
            val icon = ImageView(this).apply {
                setImageDrawable(info.loadIcon(packageManager))
                layoutParams = GridLayout.LayoutParams().apply {
                    width = dp(52); height = dp(52)
                }
            }
            val label = TextView(this).apply {
                text = info.loadLabel(packageManager).toString()
                setTextColor(Color.WHITE)
                textSize = 10f
                gravity = Gravity.CENTER
                maxWidth = dp(64)
                maxLines = 2
            }
            cell.addView(icon)
            cell.addView(label)
            cell.setOnClickListener {
                dialogRef[0]?.dismiss()
                launch(ComponentName(info.activityInfo.packageName, info.activityInfo.name))
            }
            grid.addView(cell)
        }
        val scroll = ScrollView(this).apply { addView(grid) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(localText("uiChooseAnApp"))
            .setView(scroll)
            .setNegativeButton(localText("uiClose"), null)
            .create()
        dialogRef[0] = dialog
        dialog.show()
        dialog.window?.setLayout(dp(420), dp(640))
    }

    private fun enterAppMode() {
        appMode = true
        chrome.visibility = View.GONE
        wallpaper.visibility = View.GONE
        surfaceView.visibility = View.VISIBLE
        homeHandle.visibility = View.VISIBLE
        if (surfaceReady) {
            executor.execute { attachSurface(surfaceView.holder.surface) }
        }
    }

    private fun backToDesktop() {
        appMode = false
        homeHandle.visibility = View.GONE
        surfaceView.visibility = View.GONE
        wallpaper.visibility = View.VISIBLE
        chrome.visibility = View.VISIBLE
        val attached = attachment
        if (displayId >= 0 && attached != null) executor.execute { attached.detach() }
        keySink.clearFocus()
    }

    private fun toggleKeyboard() {
        keySink.requestFocus()
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            ?.toggleSoftInput(android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT, 0)
    }

    private fun confirmExit() {
        AlertDialog.Builder(this)
            .setTitle(localText("uiExitDextopDesk"))
            .setPositiveButton(localText("uiExit")) { _, _ ->
                executor.execute {
                    attachment?.release()
                    attachment = null
                    displayId = -1
                }
                moveTaskToBack(true)
            }
            .setNegativeButton(localText("uiCancel"), null)
            .show()
    }

    // --------------------------------------------------------------- input

    private fun tapKey(keyCode: Int) {
        if (displayId < 0) return
        executor.execute {
            dispatcher.send(KeyEvent(KeyEvent.ACTION_DOWN, keyCode), displayId, waitForResult = false)
            dispatcher.send(KeyEvent(KeyEvent.ACTION_UP, keyCode), displayId, waitForResult = false)
        }
    }

    private fun forwardMotion(event: MotionEvent): Boolean {
        if (!appMode || displayId < 0) return false
        val surface = surfaceView.holder.surface
        if (surface == null || !surface.isValid) return false
        val holderWidth = surfaceView.width.toFloat().coerceAtLeast(1f)
        val holderHeight = surfaceView.height.toFloat().coerceAtLeast(1f)
        val scaled = MotionEvent.obtain(event)
        val matrix = android.graphics.Matrix()
        matrix.setScale(contentWidth / holderWidth, contentHeight / holderHeight)
        scaled.transform(matrix)
        scaled.source = event.source
        val sent = dispatcher.send(scaled, displayId, waitForResult = false)
        scaled.recycle()
        return sent
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_POWER -> return super.dispatchKeyEvent(event)
        }
        if (!appMode || displayId < 0) return super.dispatchKeyEvent(event)
        val sent = dispatcher.send(KeyEvent(event), displayId, waitForResult = false)
        return sent || super.dispatchKeyEvent(event)
    }

    override fun onBackPressed() {
        if (appMode && displayId >= 0) tapKey(KeyEvent.KEYCODE_BACK) else moveTaskToBack(true)
    }

    private fun hideSystemBars() {
        val controller = window.insetsController ?: return
        controller.hide(WindowInsets.Type.systemBars())
        controller.systemBarsBehavior =
            android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun roundRect(color: Long, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * resources.displayMetrics.density
            setColor(color.toInt())
        }
    }

    companion object {
        private const val TAG = "DextopDesk"
        private const val REQUEST_CODE = 20261
        private const val ACTION_VIEW = "android.intent.action.VIEW"
        private const val ACTION_MAIN = "android.intent.action.MAIN"
    }
}

/** Dark wallpaper with blue light glows and soft curved streaks, like the mock-up. */
private class WallpaperView(context: Context) : View(context) {
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val streakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xFF07070E.toInt())
        val w = width.toFloat()
        val h = height.toFloat()
        glowPaint.shader = RadialGradient(
            w * 0.5f, h * 0.55f, w * 0.55f,
            intArrayOf(0x33305BFF, 0x14063FA0, 0x00000000),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)
        glowPaint.shader = RadialGradient(
            w * 0.15f, h * 0.95f, w * 0.5f,
            intArrayOf(0x22188CFF, 0x00000000),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)
        glowPaint.shader = RadialGradient(
            w * 0.9f, h * 0.08f, w * 0.4f,
            intArrayOf(0x1A7C4DFF, 0x00000000),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)
        streakPaint.strokeWidth = w * 0.004f.coerceAtLeast(1.5f)
        listOf(0.32f, 0.5f, 0.68f).forEachIndexed { index, fraction ->
            streakPaint.shader = LinearGradient(
                0f, h, w, h * 0.6f,
                intArrayOf(0x001857FF, 0x2A2E7BFF, 0x001857FF),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            streakPaint.alpha = 60 - index * 15
            val path = android.graphics.Path()
            path.moveTo(-w * 0.1f, h * (fraction + 0.12f))
            path.quadTo(w * 0.5f, h * (fraction - 0.1f), w * 1.1f, h * (fraction + 0.18f))
            canvas.drawPath(path, streakPaint)
        }
    }
}
