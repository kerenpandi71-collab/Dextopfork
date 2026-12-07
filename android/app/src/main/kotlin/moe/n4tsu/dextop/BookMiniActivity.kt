package moe.n4tsu.dextop

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.InputEvent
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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import rikka.shizuku.Shizuku

/**
 * Standalone Dextop Book Mini launcher: renders a trusted virtual display
 * (system decorations enabled, so the device's own secondary-home launcher
 * and taskbar act as the desktop) into a fullscreen SurfaceView, mirroring
 * Extendroid's DesktopActivity model. A slim toolbar provides Back / Home /
 * Apps / Keyboard / Exit controls.
 */
internal class BookMiniActivity : Activity(), SurfaceHolder.Callback {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }
    private val privileged by lazy { PrivilegedAccess(TAG) }
    private val dispatcher by lazy { InputDispatcher(privileged) }

    private lateinit var root: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var keySink: EditText
    private lateinit var statusView: TextView
    private lateinit var retryView: TextView
    private lateinit var toolbar: LinearLayout
    private lateinit var toolbarHandle: TextView

    private var displayId: Int = -1
    private var attachment: MirrorAttachment? = null
    private var creating = false
    private var surfaceReady = false
    private var contentWidth = 1280
    private var contentHeight = 720
    private var contentDensity = 240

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
        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@BookMiniActivity)
            holder.setFixedSize(contentWidth, contentHeight)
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

        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            visibility = View.GONE
        }
        root.addView(
            statusView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        retryView = TextView(this).apply {
            text = localText("uiRetry")
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(64, 32, 64, 32)
            background = pillDrawable(0xFF3D5AFE.toInt())
            visibility = View.GONE
            setOnClickListener { retryView.visibility = View.GONE; ensureDisplay() }
        }
        root.addView(
            retryView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        toolbar = buildToolbar()
        root.addView(
            toolbar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        toolbarHandle = TextView(this).apply {
            text = "▴"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 24)
            setOnClickListener { toggleToolbar() }
        }
        root.addView(
            toolbarHandle,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )

        setContentView(root)
        hideSystemBars()
        Shizuku.addRequestPermissionResultListener { _, grantResult ->
            mainHandler.post {
                if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    ensureDisplay()
                } else {
                    showStatus(localText("uiDextopSAccessIsNotReadyGrantItThenSelectRetry"))
                    retryView.visibility = View.VISIBLE
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
            keySink.requestFocus()
        }
    }

    override fun onResume() {
        super.onResume()
        if (displayId >= 0 && surfaceReady && attachment != null) {
            executor.execute { attachSurface(surfaceView.holder.surface) }
        }
    }

    override fun onPause() {
        super.onPause()
        val attached = attachment
        if (displayId >= 0 && attached != null) {
            executor.execute { attached.detach() }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.execute {
            attachment?.release()
            attachment = null
        }
        executor.shutdown()
    }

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
        if (displayId >= 0 && attached != null) {
            executor.execute { attached.detach() }
        }
    }

    private fun ensureDisplay() {
        if (creating) return
        if (!privileged.isAvailable()) {
            runCatching { Shizuku.requestPermission(REQUEST_CODE) }
                .onFailure {
                    showStatus(localText("uiDextopSAccessIsNotReadyInstallShizukuAndStartIt"))
                    retryView.visibility = View.VISIBLE
                }
            return
        }
        if (displayId >= 0) {
            if (surfaceReady) attachSurface(surfaceView.holder.surface)
            return
        }
        creating = true
        runCatching {
            val platform = VirtualDisplayPlatform.inspect()
            val service = privileged.service("display", VirtualDisplayPlatform.MANAGER_INTERFACE)
            val surface = surfaceView.holder.surface
            val attached = attachment
            if (attached != null) {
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
            } else {
                val owned = platform.openOwned(
                    this,
                    service,
                    surface,
                    contentWidth,
                    contentHeight,
                    contentDensity,
                    decorations = true,
                    publicDisplay = true,
                    name = "Dextop Book Mini"
                )
                displayId = owned.displayId
                attachment = owned.attachment
            }
        }.onSuccess {
            creating = false
            statusView.visibility = View.GONE
            retryView.visibility = View.GONE
            startHome()
        }.onFailure { error ->
            creating = false
            showStatus(localText("uiTheVirtualDisplayRequestWasDeclined") + ": " + (error.message ?: error.javaClass.simpleName))
            retryView.visibility = View.VISIBLE
        }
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

    private fun startHome() {
        if (displayId < 0) return
        executor.execute {
            privileged.execute(
                "am", "start", "--display", displayId.toString(),
                "-a", Intent.ACTION_MAIN,
                "-c", Intent.CATEGORY_SECONDARY_HOME,
                "-f", "0x10000000"
            )
        }
    }

    private fun launch(component: android.content.ComponentName) {
        if (displayId < 0) return
        executor.execute {
            val intent = Intent(Intent.ACTION_MAIN)
                .setComponent(component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val options = android.app.ActivityOptions.makeBasic()
            options.launchDisplayId = displayId
            runCatching {
                val method = android.app.ActivityOptions::class.java.getMethod(
                    "setLaunchWindowingMode",
                    Int::class.javaPrimitiveType
                )
                method.invoke(options, 5)
            }
            val sent = runCatching { startActivity(intent, options.toBundle()) }
            if (sent.isFailure) {
                privileged.execute(
                    "am", "start", "--display", displayId.toString(),
                    "-n", component.flattenToString(),
                    "-f", "0x10000000"
                )
            }
        }
    }

    private fun pickApp() {
        if (displayId < 0) return
        val self = packageName
        val launchables = packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        )
            .filter { it.activityInfo.packageName != self }
            .sortedBy { it.loadLabel(packageManager).toString().lowercase() }
        if (launchables.isEmpty()) return
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
        }
        val dialogRef = arrayOfNulls<AlertDialog>(1)
        launchables.forEach { info ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(24, 20, 24, 20)
                isClickable = true
            }
            val icon = android.widget.ImageView(this).apply {
                setImageDrawable(info.loadIcon(packageManager))
                layoutParams = LinearLayout.LayoutParams(96, 96)
            }
            val label = TextView(this).apply {
                text = info.loadLabel(packageManager).toString()
                textSize = 16f
                setTextColor(Color.WHITE)
                setPadding(32, 0, 0, 0)
            }
            row.addView(icon)
            row.addView(label)
            row.setOnClickListener {
                dialogRef[0]?.dismiss()
                launch(android.content.ComponentName(
                    info.activityInfo.packageName,
                    info.activityInfo.name
                ))
            }
            container.addView(row)
        }
        val scroll = ScrollView(this).apply { addView(container) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(localText("uiChooseAnApp"))
            .setView(scroll)
            .setNegativeButton(localText("uiClose"), null)
            .create()
        dialogRef[0] = dialog
        dialog.show()
    }

    private fun toggleKeyboard() {
        keySink.requestFocus()
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        imm?.toggleSoftInput(
            android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT, 0
        )
    }

    private fun confirmExit() {
        AlertDialog.Builder(this)
            .setTitle(localText("uiExitDextopBookMini"))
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

    private fun toggleToolbar() {
        toolbar.visibility = if (toolbar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    private fun tapKey(keyCode: Int) {
        val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
        val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
        if (displayId < 0) return
        executor.execute {
            dispatcher.send(down, displayId, waitForResult = false)
            dispatcher.send(up, displayId, waitForResult = false)
        }
    }

    private fun forwardMotion(event: MotionEvent): Boolean {
        if (displayId < 0) return false
        val surface = surfaceView.holder.surface
        if (surface == null || !surface.isValid) return false
        val holderWidth = surfaceView.width.toFloat().coerceAtLeast(1f)
        val holderHeight = surfaceView.height.toFloat().coerceAtLeast(1f)
        val scaleX = contentWidth / holderWidth
        val scaleY = contentHeight / holderHeight
        val scaled = MotionEvent.obtain(event)
        val matrix = android.graphics.Matrix()
        matrix.setScale(scaleX, scaleY)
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
        if (displayId < 0) return super.dispatchKeyEvent(event)
        val copy = KeyEvent(event)
        val sent = dispatcher.send(copy, displayId, waitForResult = false)
        return sent || super.dispatchKeyEvent(event)
    }

    override fun onBackPressed() {
        tapKey(KeyEvent.KEYCODE_BACK)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        hideSystemBars()
    }

    private fun hideSystemBars() {
        val controller = window.insetsController ?: return
        controller.hide(WindowInsets.Type.systemBars())
        controller.systemBarsBehavior =
            android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun showStatus(message: String) {
        statusView.text = message
        statusView.visibility = View.VISIBLE
    }

    private fun toolbarButton(label: String): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(28, 20, 28, 20)
        }
    }

    private fun buildToolbar(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xCC1B1B1F.toInt())
            visibility = View.VISIBLE
            addView(toolbarButton("‹ " + localText("uiBack")).apply { setOnClickListener { tapKey(KeyEvent.KEYCODE_BACK) } })
            addView(toolbarButton(localText("uiHome")).apply { setOnClickListener { startHome() } })
            addView(toolbarButton(localText("uiApps")).apply { setOnClickListener { pickApp() } })
            addView(toolbarButton(localText("uiKeyboard")).apply { setOnClickListener { toggleKeyboard() } })
            addView(toolbarButton(localText("uiExit")).apply { setOnClickListener { confirmExit() } })
        }
    }

    private fun pillDrawable(color: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 48f
            setColor(color)
        }
    }

    companion object {
        private const val TAG = "DextopBookMini"
        private const val REQUEST_CODE = 20260
    }
}
