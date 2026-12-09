package ic8.aiad.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.text.format.Formatter
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Записывает GPS и сетевые координаты в CSV и показывает состояние записи и отправки. */
class MainActivity : ComponentActivity() {

    private lateinit var recordButton: ImageButton
    private lateinit var gpsView: TextView
    private lateinit var networkView: TextView
    private lateinit var uploadView: TextView
    private lateinit var recTimeView: TextView
    private lateinit var recInfoView: TextView
    private lateinit var permissionPanel: View

    private val locationLogger by lazy { LocationLogger(this) }
    private var uploads: List<WorkInfo> = emptyList()

    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        /** Обновляет экран, завершает запись при ошибке файла и планирует следующий такт. */
        override fun run() {
            if (locationLogger.log?.failed == true) stopRecording()
            updateStatus()
            ticker.postDelayed(this, 1000L)
        }
    }

    private val permissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            startIfPermitted()
        }

    /**
     * Связывает элементы экрана и запрашивает доступ к геолокации.
     *
     * @param savedInstanceState Сохранённое состояние Activity или null при первом запуске.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        recordButton = findViewById(R.id.record)
        gpsView = findViewById(R.id.status_gps)
        networkView = findViewById(R.id.status_network)
        uploadView = findViewById(R.id.status_upload)
        recTimeView = findViewById(R.id.rec_time)
        recInfoView = findViewById(R.id.rec_info)
        permissionPanel = findViewById(R.id.permission_panel)
        recordButton.setOnClickListener { toggleRecording() }
        findViewById<View>(R.id.open_settings).setOnClickListener { openAppSettings() }

        if (BuildConfig.DEBUG) {
            uploadView.visibility = View.VISIBLE
            WorkManager.getInstance(this)
                .getWorkInfosByTagLiveData(UploadWorker.TAG_UPLOAD)
                .observe(this) { infos ->
                    uploads = infos
                    updateUploadRow()
                }
        }
        updateStatus()
        if (!hasLocationPermission()) permissionRequest.launch(LOCATION_PERMISSIONS)
    }

    /** Подключает источники координат при открытии экрана, в том числе после настроек телефона. */
    override fun onStart() {
        super.onStart()
        startIfPermitted()
    }

    /** Завершает текущую запись при уходе с экрана. */
    override fun onPause() {
        stopRecording()
        super.onPause()
    }

    /** Останавливает обновление экрана и освобождает подписки на координаты. */
    override fun onStop() {
        ticker.removeCallbacks(tick)
        locationLogger.stop()
        super.onStop()
    }

    /**
     * Проверяет доступ к точной геолокации.
     *
     * @return true, если доступны точные GPS-координаты.
     */
    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** Включает получение координат и кнопку записи после выдачи разрешения. */
    private fun startIfPermitted() {
        val allowed = hasLocationPermission()
        permissionPanel.visibility = if (allowed) View.GONE else View.VISIBLE
        recordButton.isEnabled = allowed
        recordButton.alpha = if (allowed) 1f else 0.4f
        if (!allowed) return

        locationLogger.start()
        ticker.removeCallbacks(tick)
        ticker.post(tick)
    }

    /** Открывает системную страницу разрешений приложения. */
    private fun openAppSettings() {
        val uri = Uri.fromParts("package", packageName, null)
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
    }

    /**
     * Выбирает каталог для CSV.
     *
     * @return Каталог записей Movies или внутренний каталог, если внешнее хранилище недоступно.
     */
    private fun recordingsDir(): File = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir

    /** Открывает CSV для новой записи или закрывает текущий. */
    private fun toggleRecording() {
        if (locationLogger.log != null) {
            stopRecording()
            return
        }

        val startedNanos = SystemClock.elapsedRealtimeNanos()
        val name = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val file = File(recordingsDir(), "$name.csv")
        val log = CsvLog(file, LocationLogger.HEADER, startedNanos)
        if (log.failed) {
            showRecordError()
            return
        }
        locationLogger.log = log
        showRecording(true)
    }

    /** Закрывает CSV и ставит успешно сохранённый файл в очередь отправки. */
    private fun stopRecording() {
        val log = locationLogger.log ?: return
        locationLogger.log = null
        log.close()
        showRecording(false)
        if (log.failed) {
            showRecordError()
        } else if (UploadWorker.isConfigured) {
            UploadWorker.enqueue(this, log.file)
        }
    }

    /** Сообщает об ошибке сохранения координат. */
    private fun showRecordError() {
        Toast.makeText(this, R.string.error_storage, Toast.LENGTH_LONG).show()
    }

    /**
     * Показывает значок старта или остановки и обновляет панель записи.
     *
     * @param active Идёт ли запись.
     */
    private fun showRecording(active: Boolean) {
        recordButton.setImageResource(if (active) R.drawable.ic_stop else R.drawable.ic_record)
        recordButton.contentDescription =
            getString(if (active) R.string.record_stop else R.string.record_start)
        updateRecordingPanel()
    }

    /** Обновляет точность координат, состояние отправки и таймер. */
    private fun updateStatus() {
        val gps = locationLogger.freshAccuracy(LocationManager.GPS_PROVIDER, GPS_MAX_AGE_MS)
        setRow(
            gpsView,
            gps?.let { getString(R.string.status_gps, it) } ?: gpsMissingText(),
            when {
                gps == null -> R.color.bad
                gps <= GOOD_GPS_ACCURACY_M -> R.color.good
                else -> R.color.warn
            },
        )
        val network =
            locationLogger.freshAccuracy(LocationManager.NETWORK_PROVIDER, NETWORK_MAX_AGE_MS)
        setRow(
            networkView,
            network?.let { getString(R.string.status_network, it) }
                ?: getString(R.string.status_network_none),
            if (network != null) R.color.good else R.color.warn,
        )
        if (BuildConfig.DEBUG) updateUploadRow()
        updateRecordingPanel()
    }

    /** Показывает длину очереди или результат отправки последней записи. */
    private fun updateUploadRow() {
        val pending = uploads.count { !it.state.isFinished }
        val latest = uploads.maxByOrNull { UploadWorker.recordingOf(it) }
        when {
            !UploadWorker.isConfigured ->
                setRow(uploadView, getString(R.string.status_upload_off), R.color.warn)
            pending > 0 ->
                setRow(uploadView, getString(R.string.status_upload_pending, pending), R.color.warn)
            latest == null ->
                setRow(uploadView, getString(R.string.status_upload_idle), R.color.idle)
            latest.state == WorkInfo.State.FAILED -> setRow(
                uploadView,
                getString(
                    R.string.status_upload_failed,
                    latest.outputData.getString(UploadWorker.KEY_ERROR).orEmpty(),
                ),
                R.color.bad,
            )
            else -> setRow(uploadView, getString(R.string.status_upload_done), R.color.good)
        }
    }

    /**
     * Заполняет строку состояния и окрашивает её точку.
     *
     * @param view Строка состояния на экране.
     * @param text Текст строки.
     * @param color Идентификатор цвета точки.
     */
    private fun setRow(view: TextView, text: String, color: Int) {
        view.text = text
        view.compoundDrawableTintList = ColorStateList.valueOf(getColor(color))
    }

    /**
     * Различает выключенный GPS и отсутствие свежей точки.
     *
     * @return Текст строки GPS.
     */
    private fun gpsMissingText(): String = getString(
        if (locationLogger.isGpsEnabled()) R.string.status_gps_none else R.string.status_gps_off
    )

    /** Показывает прошедшее время записи, размер CSV и свободное место. */
    private fun updateRecordingPanel() {
        val log = locationLogger.log
        recTimeView.visibility = if (log == null) View.GONE else View.VISIBLE
        if (log != null) {
            val seconds = (SystemClock.elapsedRealtimeNanos() - log.startedNanos) / 1_000_000_000
            recTimeView.text = formatDuration(seconds)
            recTimeView.compoundDrawableTintList = ColorStateList.valueOf(
                if (seconds % 2 == 0L) getColor(R.color.record) else Color.TRANSPARENT
            )
        }

        val free = StatFs(recordingsDir().path).availableBytes
        recInfoView.text = listOfNotNull(
            log?.let { Formatter.formatShortFileSize(this, it.file.length()) },
            getString(R.string.free_space, Formatter.formatShortFileSize(this, free)),
        ).joinToString(" · ")
    }

    /**
     * Форматирует длительность записи.
     *
     * @param seconds Число секунд со старта записи.
     * @return Время в формате MM:SS или H:MM:SS.
     */
    private fun formatDuration(seconds: Long): String {
        val hours = seconds / 3600
        val minutes = seconds % 3600 / 60
        val remainder = seconds % 60
        return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, remainder)
        else String.format(Locale.ROOT, "%02d:%02d", minutes, remainder)
    }

    private companion object {
        val LOCATION_PERMISSIONS = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )

        const val GPS_MAX_AGE_MS = 5_000L
        const val NETWORK_MAX_AGE_MS = 30_000L
        const val GOOD_GPS_ACCURACY_M = 20
    }
}
