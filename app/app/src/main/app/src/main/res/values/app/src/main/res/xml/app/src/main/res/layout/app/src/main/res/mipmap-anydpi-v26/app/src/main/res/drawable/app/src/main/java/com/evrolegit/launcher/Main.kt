package com.evrolegit.launcher

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

// ==================== ключи доступа ====================

object Keys {
    // Ключи доступа к EvroLegit. Выдавай их тем, кому даёшь лаунчер.
    val VALID: Set<String> = setOf(
        "EVRO-7HK2-9QMD-X4RP",
        "EVRO-T3W8-C5JN-B2YK",
        "EVRO-PL4Z-M6VD-Q8ST",
        "EVRO-2026-EVRO-LEGT"
    )
}

object KeyValidator {

    fun isValid(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val key = raw.trim().uppercase()
        return Keys.VALID.contains(key)
    }

    // Серверная проверка ключей (по желанию, позже):
    // замени тело isValid на запрос к своему API, например
    // GET https://твой-сервер/check?key=EVRO-XXXX-XXXX-XXXX -> {"valid": true}
    // и пересобери APK. Сейчас проверка локальная — ключи зашиты в Keys.
}

// ==================== настройки ====================

class SettingsStore(context: Context) {

    val prefs: SharedPreferences =
        context.getSharedPreferences("evrolegit_settings", Context.MODE_PRIVATE)

    private val ctx: Context = context.applicationContext

    var savedKey: String?
        get() = prefs.getString("key", null)
        set(v) = prefs.edit().putString("key", v).apply()

    var crosshairColor: Int
        get() = prefs.getInt("ch_color", 0xFF00E676.toInt())
        set(v) = prefs.edit().putInt("ch_color", v).apply()

    var crosshairSize: Int
        get() = prefs.getInt("ch_size", 40)
        set(v) = prefs.edit().putInt("ch_size", v).apply()

    var crosshairThickness: Int
        get() = prefs.getInt("ch_thick", 3)
        set(v) = prefs.edit().putInt("ch_thick", v).apply()

    var crosshairOpacityPct: Int
        get() = prefs.getInt("ch_opacity", 100)
        set(v) = prefs.edit().putInt("ch_opacity", v).apply()

    var crosshairDot: Boolean
        get() = prefs.getBoolean("ch_dot", true)
        set(v) = prefs.edit().putBoolean("ch_dot", v).apply()

    var crosshairOutline: Boolean
        get() = prefs.getBoolean("ch_outline", true)
        set(v) = prefs.edit().putBoolean("ch_outline", v).apply()

    var triggerRadius: Int
        get() = prefs.getInt("tr_radius", 30)
        set(v) = prefs.edit().putInt("tr_radius", v).apply()

    var triggerMinDelay: Long
        get() = prefs.getLong("tr_min_delay", 30L)
        set(v) = prefs.edit().putLong("tr_min_delay", v).apply()

    var triggerMaxDelay: Long
        get() = prefs.getLong("tr_max_delay", 120L)
        set(v) = prefs.edit().putLong("tr_max_delay", v).apply()

    var triggerTolerance: Int
        get() = prefs.getInt("tr_tol", 60)
        set(v) = prefs.edit().putInt("tr_tol", v).apply()

    var fireX: Int
        get() = prefs.getInt("fire_x", 0)
        set(v) = prefs.edit().putInt("fire_x", v).apply()

    var fireY: Int
        get() = prefs.getInt("fire_y", 0)
        set(v) = prefs.edit().putInt("fire_y", v).apply()

    fun ensureFireDefaults() {
        if (prefs.getInt("fire_x", 0) == 0 && prefs.getInt("fire_y", 0) == 0) {
            val dm = ctx.resources.displayMetrics
            prefs.edit()
                .putInt("fire_x", (dm.widthPixels * 0.86f).toInt())
                .putInt("fire_y", (dm.heightPixels * 0.80f).toInt())
                .apply()
        }
    }
}

// ==================== служба прицела ====================

class CrosshairService : Service(), SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var wm: WindowManager
    private lateinit var store: SettingsStore
    private var crosshairView: CrosshairView? = null
    private var calibView: CalibrationView? = null

    companion object {
        const val CHANNEL = "crosshair"
        const val NOTIF_ID = 2001
        const val ACTION_STOP = "com.evrolegit.launcher.action.CROSSHAIR_STOP"
        const val ACTION_CALIBRATE = "com.evrolegit.launcher.action.CROSSHAIR_CALIBRATE"
        @Volatile var isRunning = false
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        store = SettingsStore(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Прицел EvroLegit", NotificationManager.IMPORTANCE_LOW)
        )
        store.prefs.registerOnSharedPreferenceChangeListener(this)
    }

    @SuppressLint("ForegroundServiceType")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        isRunning = true

        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CALIBRATE -> {
                addCrosshair()
                toggleCalibration()
            }
            else -> addCrosshair()
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val calibPi = PendingIntent.getService(
            this, 1,
            Intent(this, CrosshairService::class.java).setAction(ACTION_CALIBRATE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPi = PendingIntent.getService(
            this, 2,
            Intent(this, CrosshairService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("EvroLegit — прицел")
            .setContentText("Работает поверх игры")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .addAction(Notification.Action.Builder(null, "Кнопка огня", calibPi).build())
            .addAction(Notification.Action.Builder(null, "Стоп", stopPi).build())
            .setOngoing(true)
            .build()
    }

    private fun addCrosshair() {
        if (crosshairView != null) return
        val view = CrosshairView(this, store)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }
        wm.addView(view, params)
        crosshairView = view
    }

    private fun removeCrosshair() {
        crosshairView?.let { runCatching { wm.removeView(it) } }
        crosshairView = null
    }

    private fun toggleCalibration() {
        if (calibView != null) {
            removeCalibration()
            return
        }
        val view = CalibrationView(this, store) {
            removeCalibration()
            toast("Позиция кнопки огня сохранена")
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        wm.addView(view, params)
        calibView = view
        toast("Перетащи круг на кнопку огня. Двойной тап по кругу — сохранить.")
    }

    private fun removeCalibration() {
        calibView?.let { runCatching { wm.removeView(it) } }
        calibView = null
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onSharedPreferenceChanged(prefs: SharedPreferences?, key: String?) {
        crosshairView?.requestLayout()
        crosshairView?.invalidate()
    }

    override fun onDestroy() {
        isRunning = false
        runCatching { store.prefs.unregisterOnSharedPreferenceChangeListener(this) }
        removeCalibration()
        removeCrosshair()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

class CrosshairView(context: android.content.Context, private val store: SettingsStore) :
    View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = store.crosshairSize * 2 + store.crosshairThickness * 2 + 24
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        val size = store.crosshairSize.toFloat()
        val thick = store.crosshairThickness.toFloat()
        val gap = size * 0.28f
        val cx = width / 2f
        val cy = height / 2f

        paint.strokeCap = Paint.Cap.ROUND
        paint.style = Paint.Style.STROKE

        if (store.crosshairOutline) {
            paint.color = Color.BLACK
            paint.alpha = 255
            paint.strokeWidth = thick + 3f
            drawCross(canvas, cx, cy, size, gap)
        }

        paint.color = store.crosshairColor
        paint.alpha = store.crosshairOpacityPct * 255 / 100
        paint.strokeWidth = thick
        drawCross(canvas, cx, cy, size, gap)

        if (store.crosshairDot) {
            paint.style = Paint.Style.FILL
            canvas.drawCircle(cx, cy, thick, paint)
        }
    }

    private fun drawCross(canvas: Canvas, cx: Float, cy: Float, size: Float, gap: Float) {
        canvas.drawLine(cx - gap - size, cy, cx - gap, cy, paint)
        canvas.drawLine(cx + gap, cy, cx + gap + size, cy, paint)
        canvas.drawLine(cx, cy - gap - size, cx, cy - gap, paint)
        canvas.drawLine(cx, cy + gap, cx, cy + gap + size, paint)
    }
}

class CalibrationView(
    context: android.content.Context,
    private val store: SettingsStore,
    private val onDone: () -> Unit
) : View(context) {

    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 255, 64, 64)
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 255, 64, 64)
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        textAlign = Paint.Align.CENTER
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }

    private var cx = 0f
    private var cy = 0f

    private val detector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                store.fireX = cx.toInt()
                store.fireY = cy.toInt()
                onDone()
                return true
            }
        }
    )

    init {
        cx = store.fireX.toFloat()
        cy = store.fireY.toFloat()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawCircle(cx, cy, 46f, circlePaint)
        canvas.drawCircle(cx, cy, 7f, fillPaint)
        canvas.drawText(
            "Перетащи на кнопку огня • двойной тап — сохранить",
            width / 2f, 80f, textPaint
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        detector.onTouchEvent(event)
        if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
            cx = event.x
            cy = event.y
            invalidate()
        }
        return true
    }
}

// ==================== служба авто-выстрела ====================

class TriggerService : Service() {

    private lateinit var store: SettingsStore
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loopJob: Job? = null
    private var lastShotAt = 0L
    private var cooldownMs = 250L

    companion object {
        const val CHANNEL = "trigger"
        const val NOTIF_ID = 2002
        const val ACTION_STOP = "com.evrolegit.launcher.action.TRIGGER_STOP"
        @Volatile var isRunning = false
    }

    override fun onCreate() {
        super.onCreate()
        store = SettingsStore(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Авто-выстрел EvroLegit", NotificationManager.IMPORTANCE_LOW)
        )
    }

    @SuppressLint("ForegroundServiceType")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        if (isRunning) return START_NOT_STICKY

        val code = intent?.getIntExtra("code", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data = intent?.let { IntentCompat.getParcelableExtra(it, "data", Intent::class.java) }
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = try {
            mpm.getMediaProjection(code, data)
        } catch (e: Exception) {
            null
        }
        if (projection == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, null)

        val dm = realMetrics()
        val w = dm.widthPixels
        val h = dm.heightPixels

        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        virtualDisplay = projection?.createVirtualDisplay(
            "EvroLegitCapture", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, null
        )
        if (virtualDisplay == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        loopJob = scope.launch { analysisLoop(w, h) }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun realMetrics(): DisplayMetrics {
        val wm = getSystemService(WindowManager::class.java)
        val dm = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(dm)
        return dm
    }

    private fun buildNotification(): Notification {
        val stopPi = PendingIntent.getService(
            this, 3,
            Intent(this, TriggerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("EvroLegit — авто-выстрел")
            .setContentText("Захват экрана и анализ идут")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .addAction(Notification.Action.Builder(null, "Стоп", stopPi).build())
            .setOngoing(true)
            .build()
    }

    private suspend fun analysisLoop(w: Int, h: Int) {
        while (scope.isActive && isRunning) {
            var image: Image? = null
            try {
                image = imageReader?.acquireLatestImage()
            } catch (e: Exception) {
                // кадр не готов — просто пропускаем
            }
            if (image != null) {
                try {
                    analyzeFrame(image, w, h)
                } catch (e: Exception) {
                    // битый кадр — пропускаем
                } finally {
                    image.close()
                }
            }
            delay(35) // ~25 проверок в секунду
        }
    }

    private fun analyzeFrame(image: Image, w: Int, h: Int) {
        val plane = image.planes.firstOrNull() ?: return
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride

        val cx = w / 2
        val cy = h / 2
        val radius = store.triggerRadius
        val tolerance = store.triggerTolerance.coerceIn(0, 100)

        val satMin = 0.55f - tolerance * 0.003f
        val brightMin = 120 - tolerance / 2

        var hits = 0
        val needed = 4
        val step = 2

        var y = cy - radius
        while (y <= cy + radius && hits < needed) {
            var x = cx - radius
            while (x <= cx + radius && hits < needed) {
                val px = buffer.getInt(y * rowStride + x * pixelStride)
                val r = px and 0xFF
                val g = (px shr 8) and 0xFF
                val b = (px shr 16) and 0xFF
                if (isEnemyRed(r, g, b, satMin, brightMin)) hits++
                x += step
            }
            y += step
        }
        if (hits >= needed) fire()
    }

    private fun isEnemyRed(r: Int, g: Int, b: Int, satMin: Float, brightMin: Int): Boolean {
        if (r < brightMin) return false
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        if (max == 0) return false
        val sat = (max - min) / max.toFloat()
        if (sat < satMin) return false
        return r > g * 1.35f && r > b * 1.35f
    }

    private fun fire() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastShotAt < cooldownMs) return
        lastShotAt = now
        cooldownMs = Random.nextLong(150, 320)

        val minD = store.triggerMinDelay
        val maxD = maxOf(store.triggerMaxDelay, minD + 1)
        scope.launch {
            delay(Random.nextLong(minD, maxD))
            val jx = store.fireX + Random.nextInt(-4, 5)
            val jy = store.fireY + Random.nextInt(-4, 5)
            TapAccessibilityService.tap(jx.toFloat(), jy.toFloat())
        }
    }

    override fun onDestroy() {
        isRunning = false
        loopJob?.cancel()
        scope.cancel()
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.stop() }
        virtualDisplay = null
        imageReader = null
        projection = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

// ==================== автотап ====================

class TapAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    private fun doTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 40))
            .build()
        dispatchGesture(gesture, null, null)
    }

    companion object {
        @Volatile private var instance: TapAccessibilityService? = null
        private val mainHandler = Handler(Looper.getMainLooper())

        fun tap(x: Float, y: Float) {
            mainHandler.post { instance?.doTap(x, y) }
        }

        fun isConnected(): Boolean = instance != null
    }
}

// ==================== главный экран ====================

class MainActivity : AppCompatActivity() {

    private lateinit var store: SettingsStore
    private var syncing = false

    private val colorValues = listOf(
        0xFF00E676.toInt(), 0xFFFF1744.toInt(), 0xFF00E5FF.toInt(),
        0xFFFFEA00.toInt(), 0xFFFF4081.toInt(), 0xFFFFFFFF.toInt()
    )
    private val colorIds = listOf(
        R.id.rbGreen, R.id.rbRed, R.id.rbCyan, R.id.rbYellow, R.id.rbPink, R.id.rbWhite
    )

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val svc = Intent(this, TriggerService::class.java)
                    .putExtra("code", result.resultCode)
                    .putExtra("data", result.data)
                ContextCompat.startForegroundService(this, svc)
                setSwitch(R.id.swTrigger, true)
            } else {
                setSwitch(R.id.swTrigger, false)
                toast("Захват экрана не разрешён")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = SettingsStore(this)
        store.ensureFireDefaults()

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        initSettingsUi()
        setupLogin()
        setupGameButton()
        setupCrosshair()
        setupTrigger()

        if (KeyValidator.isValid(store.savedKey)) showMain() else showLogin()
    }

    private fun <T : View> v(id: Int): T = findViewById(id)

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun setSwitch(id: Int, checked: Boolean) {
        syncing = true
        v<SwitchCompat>(id).isChecked = checked
        syncing = false
    }

    private fun setupLogin() {
        v<Button>(R.id.btnLogin).setOnClickListener {
            val key = v<EditText>(R.id.inputKey).text.toString().trim()
            if (KeyValidator.isValid(key)) {
                store.savedKey = key.uppercase()
                toast("Ключ принят!")
                showMain()
            } else {
                toast("Неверный ключ")
            }
        }

        v<Button>(R.id.btnLogout).setOnClickListener {
            store.savedKey = null
            stopService(Intent(this, CrosshairService::class.java))
            stopService(Intent(this, TriggerService::class.java))
            showLogin()
        }
    }

    private fun showLogin() {
        v<LinearLayout>(R.id.boxLogin).visibility = LinearLayout.VISIBLE
        v<LinearLayout>(R.id.boxMain).visibility = LinearLayout.GONE
    }

    private fun showMain() {
        v<LinearLayout>(R.id.boxLogin).visibility = LinearLayout.GONE
        v<LinearLayout>(R.id.boxMain).visibility = LinearLayout.VISIBLE
        syncSwitches()
    }

    private fun setupGameButton() {
        v<Button>(R.id.btnGame).setOnClickListener {
            val launch = packageManager.getLaunchIntentForPackage("com.axlebolt.standoff2")
            if (launch != null) startActivity(launch)
            else toast("Standoff 2 не найден на устройстве")
        }
    }

    private fun setupCrosshair() {
        v<SwitchCompat>(R.id.swCrosshair).setOnCheckedChangeListener { _, checked ->
            if (syncing) return@setOnCheckedChangeListener
            if (checked) {
                if (!Settings.canDrawOverlays(this)) {
                    toast("Разреши EvroLegit рисовать поверх других приложений")
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                    setSwitch(R.id.swCrosshair, false)
                } else {
                    ContextCompat.startForegroundService(
                        this, Intent(this, CrosshairService::class.java)
                    )
                }
            } else {
                stopService(Intent(this, CrosshairService::class.java))
            }
        }

        v<Button>(R.id.btnCrossSettings).setOnClickListener {
            val panel = v<LinearLayout>(R.id.panelCross)
            panel.visibility =
                if (panel.visibility == LinearLayout.VISIBLE) LinearLayout.GONE
                else LinearLayout.VISIBLE
        }

        colorIds.forEachIndexed { i, id ->
            v<RadioButton>(id).setOnCheckedChangeListener { _, checked ->
                if (checked && !syncing) store.crosshairColor = colorValues[i]
            }
        }

        onSeek(R.id.sbSize) { store.crosshairSize = 10 + it }
        onSeek(R.id.sbThick) { store.crosshairThickness = 1 + it }
        onSeek(R.id.sbOpacity) { store.crosshairOpacityPct = (20 + it).coerceIn(20, 100) }

        v<CheckBox>(R.id.cbDot).setOnCheckedChangeListener { _, checked ->
            if (!syncing) store.crosshairDot = checked
        }
        v<CheckBox>(R.id.cbOutline).setOnCheckedChangeListener { _, checked ->
            if (!syncing) store.crosshairOutline = checked
        }
    }

    private fun setupTrigger() {
        v<SwitchCompat>(R.id.swTrigger).setOnCheckedChangeListener { _, checked ->
            if (syncing) return@setOnCheckedChangeListener
            if (checked) {
                if (!Settings.canDrawOverlays(this)) {
                    toast("Сначала разреши рисовать поверх приложений (для прицела)")
                    setSwitch(R.id.swTrigger, false)
                    return@setOnCheckedChangeListener
                }
                if (!isAccessibilityOn()) {
                    toast("Включи EvroLegit в «Специальных возможностях» и вернись")
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    setSwitch(R.id.swTrigger, false)
                    return@setOnCheckedChangeListener
                }
                val mpm = getSystemService(MediaProjectionManager::class.java)
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            } else {
                stopService(Intent(this, TriggerService::class.java))
            }
        }

        v<Button>(R.id.btnTrigSettings).setOnClickListener {
            val panel = v<LinearLayout>(R.id.panelTrigger)
            panel.visibility =
                if (panel.visibility == LinearLayout.VISIBLE) LinearLayout.GONE
                else LinearLayout.VISIBLE
        }

        onSeek(R.id.sbRadius) { store.triggerRadius = 5 + it }
        onSeek(R.id.sbMinDelay) { store.triggerMinDelay = it.toLong() }
        onSeek(R.id.sbMaxDelay) { store.triggerMaxDelay = it.toLong() }
        onSeek(R.id.sbTolerance) { store.triggerTolerance = it }

        v<Button>(R.id.btnCalibrate).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                toast("Сначала разреши рисовать поверх приложений")
                return@setOnClickListener
            }
            val i = Intent(this, CrosshairService::class.java)
                .setAction(CrosshairService.ACTION_CALIBRATE)
            ContextCompat.startForegroundService(this, i)
            toast("Открой игру, перетащи круг на кнопку огня и дважды нажми на него")
        }
    }

    private fun onSeek(id: Int, apply: (Int) -> Unit) {
        v<SeekBar>(id).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && !syncing) apply(progress)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun initSettingsUi() {
        v<SeekBar>(R.id.sbSize).progress = store.crosshairSize - 10
        v<SeekBar>(R.id.sbThick).progress = store.crosshairThickness - 1
        v<SeekBar>(R.id.sbOpacity).progress = store.crosshairOpacityPct - 20
        v<CheckBox>(R.id.cbDot).isChecked = store.crosshairDot
        v<CheckBox>(R.id.cbOutline).isChecked = store.crosshairOutline
        val idx = colorValues.indexOf(store.crosshairColor)
        if (idx in colorIds.indices) v<RadioButton>(colorIds[idx]).isChecked = true

        v<SeekBar>(R.id.sbRadius).progress = store.triggerRadius - 5
        v<SeekBar>(R.id.sbMinDelay).progress = store.triggerMinDelay.toInt()
        v<SeekBar>(R.id.sbMaxDelay).progress = store.triggerMaxDelay.toInt()
        v<SeekBar>(R.id.sbTolerance).progress = store.triggerTolerance
        v<TextView>(R.id.tvFirePos).text = "Кнопка огня: x=${store.fireX}, y=${store.fireY}"
    }

    override fun onResume() {
        super.onResume()
        if (KeyValidator.isValid(store.savedKey)) syncSwitches()
    }

    private fun syncSwitches() {
        syncing = true
        v<SwitchCompat>(R.id.swCrosshair).isChecked = CrosshairService.isRunning
        v<SwitchCompat>(R.id.swTrigger).isChecked = TriggerService.isRunning
        v<TextView>(R.id.tvFirePos).text = "Кнопка огня: x=${store.fireX}, y=${store.fireY}"
        syncing = false
    }

    private fun isAccessibilityOn(): Boolean {
        if (TapAccessibilityService.isConnected()) return true
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains("com.evrolegit.launcher")
    }
}
