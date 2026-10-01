package ic8.aiad.app

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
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
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Один экран: превью камеры, состояние GPS, сети и вышек, таймер записи и кнопка. Рядом с каждым
 * MP4 появляются три CSV с тем же именем: координаты (`.csv`), вышки (`_cells.csv`) и ориентация
 * телефона (`_imu.csv`). Отладочная сборка пишет ещё спутники (`_gnss.csv`) и описание записи
 * (`_meta.json`). Файлы лежат в `Android/data/ic8.aiad.app/files/Movies`.
 */
class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var recordButton: ImageButton
    private lateinit var gpsView: TextView
    private lateinit var networkView: TextView
    private lateinit var cellsView: TextView
    private lateinit var uploadView: TextView
    private lateinit var recTimeView: TextView
    private lateinit var recInfoView: TextView
    private lateinit var permissionPanel: View

    // Отладочная сборка пишет больше: спутники, описание записи, RSRQ и SINR сот. Ещё она держит
    // мобильное соединение, чтобы модем отдавал timing advance.
    private val debugExtras by lazy {
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private val locationLogger by lazy { LocationLogger(this) }
    private val cellLogger by lazy { CellLogger(this, extended = debugExtras) }
    private val imuLogger by lazy { ImuLogger(this) }
    private val gnssLogger by lazy { if (debugExtras) GnssLogger(this) else null }
    private val keepAlive by lazy { if (debugExtras) KeepAlive(this) else null }

    private var cameraStarted = false
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var recordingPrefix: String? = null
    private var startEventNanos = 0L
    private var firstFrameNanos = Long.MAX_VALUE
    private var logsSynced = false

    // Сколько видео уже записано, по последнему событию CameraX. Из этого считается таймер.
    private var recordedNanos = 0L
    private var recordedBytes = 0L
    private var blinkOn = false

    // Задачи отправки на отладочный сервер, по одной на запись.
    private var uploads: List<WorkInfo> = emptyList()

    // Раз в секунду опрашиваем вышки и обновляем экран.
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        /** Опрашивает модем, обновляет экран и планирует следующий такт через секунду. */
        override fun run() {
            cellLogger.poll()
            updateStatus()
            ticker.postDelayed(this, 1000L)
        }
    }

    private val permissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (!startIfPermitted()) permissionPanel.visibility = View.VISIBLE
        }

    /**
     * Создаёт экран, связывает элементы интерфейса и запрашивает недостающие разрешения.
     *
     * @param savedInstanceState Сохранённое состояние Activity или `null` при первом запуске.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        previewView = findViewById(R.id.preview)
        recordButton = findViewById(R.id.record)
        gpsView = findViewById(R.id.status_gps)
        networkView = findViewById(R.id.status_network)
        cellsView = findViewById(R.id.status_cells)
        uploadView = findViewById(R.id.status_upload)
        recTimeView = findViewById(R.id.rec_time)
        recInfoView = findViewById(R.id.rec_info)
        permissionPanel = findViewById(R.id.permission_panel)
        recordButton.setOnClickListener { toggleRecording() }
        findViewById<View>(R.id.open_settings).setOnClickListener { openAppSettings() }
        if (debugExtras) {
            uploadView.visibility = View.VISIBLE
            WorkManager.getInstance(this)
                .getWorkInfosByTagLiveData(UploadWorker.TAG_UPLOAD)
                .observe(this) { infos ->
                    uploads = infos
                    updateStatus()
                }
        }
        // Свободное место и строки состояния видны сразу, ещё до выдачи доступа.
        updateStatus()

        if (!hasPermissions()) permissionRequest.launch(PERMISSIONS)
    }

    /** Запускает камеру и сбор телеметрии, когда Activity становится видимой. */
    override fun onStart() {
        super.onStart()
        // Сюда же попадаем после настроек телефона, если доступ выдали там.
        startIfPermitted()
    }

    /** Останавливает активную запись до того, как CameraX закроет камеру. */
    override fun onPause() {
        // CameraX закрывает камеру по событию ON_STOP, а оно приходит раньше нашего onStop().
        // Останавливаем запись здесь, пока камера работает, иначе MP4 закроется с ошибкой
        // «источник неактивен».
        recording?.stop()
        super.onPause()
    }

    /** Останавливает периодическое обновление и получение координат и спутников. */
    override fun onStop() {
        ticker.removeCallbacks(tick)
        locationLogger.stop()
        gnssLogger?.stop()
        super.onStop()
    }

    /**
     * Проверяет разрешения на камеру и точную геолокацию.
     *
     * @return `true`, если выданы все обязательные разрешения.
     */
    private fun hasPermissions() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Запускает камеру, геолокацию и опрос вышек, если доступ уже выдан.
     *
     * @return `true`, если обязательные разрешения есть и службы запущены.
     */
    private fun startIfPermitted(): Boolean {
        if (!hasPermissions()) return false
        permissionPanel.visibility = View.GONE
        if (!cameraStarted) {
            cameraStarted = true
            startCamera()
        }
        locationLogger.start()
        gnssLogger?.start()
        ticker.removeCallbacks(tick)
        ticker.post(tick)
        return true
    }

    /** Открывает системную страницу разрешений текущего приложения. */
    private fun openAppSettings() {
        val uri = Uri.fromParts("package", packageName, null)
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
    }

    /** Подключает превью задней камеры и подготовленный видеорекордер к Activity. */
    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val preview = Preview.Builder().build()
            preview.setSurfaceProvider(previewView.surfaceProvider)
            val capture = VideoCapture.withOutput(
                Recorder.Builder().setQualitySelector(VIDEO_QUALITY).build()
            )
            val provider = providerFuture.get()
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
            videoCapture = capture
            setRecordEnabled(true)
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * Выбирает каталог приложения для видео и файлов телеметрии.
     *
     * @return Внешний каталог Movies или внутренний каталог файлов, если внешний недоступен.
     */
    private fun recordingsDir() = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir

    /** Начинает новую запись или просит CameraX завершить текущую. */
    private fun toggleRecording() {
        recording?.let {
            // Кнопка вернётся, когда CameraX допишет файл (событие Finalize).
            setRecordEnabled(false)
            it.stop()
            return
        }
        val capture = videoCapture ?: return
        val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val prefix = File(recordingsDir(), name).path
        recordingPrefix = prefix
        // Поворот записывается в MP4 при старте, поэтому берём его у экрана прямо сейчас:
        // телефон могли закрепить в держателе вверх ногами.
        previewView.display?.let { capture.targetRotation = it.rotation }
        recordedNanos = 0L
        recordedBytes = 0L
        recording = capture.output
            .prepareRecording(this, FileOutputOptions.Builder(File("$prefix.mp4")).build())
            .start(ContextCompat.getMainExecutor(this)) { onRecordEvent(it) }
        showRecording(true)
    }

    /**
     * Обновляет состояние записи по событию CameraX и завершает связанные файлы.
     *
     * @param event Событие запуска, прогресса или завершения записи.
     */
    private fun onRecordEvent(event: VideoRecordEvent) {
        recordedNanos = event.recordingStats.recordedDurationNanos
        recordedBytes = event.recordingStats.numBytesRecorded
        when (event) {
            is VideoRecordEvent.Start -> recordingPrefix?.let { openLogs(it) }
            is VideoRecordEvent.Status -> onRecordStatus(event.recordingStats.recordedDurationNanos)
            is VideoRecordEvent.Finalize -> {
                // Запись короче секунды: берём лучшую оценку, какая есть, а без кадров — старт.
                if (!logsSynced) {
                    syncLogs(firstFrameNanos.takeIf { it != Long.MAX_VALUE } ?: startEventNanos)
                }
                if (debugExtras) recordingPrefix?.let { writeMeta(it) }
                closeLogs()
                if (UploadWorker.isConfigured) {
                    recordingPrefix?.let { UploadWorker.enqueue(this, it) }
                }
                recording = null
                showRecording(false)
                setRecordEnabled(true)
                if (event.hasError()) {
                    Toast.makeText(this, recordErrorText(event.error), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * Подбирает понятный текст для кода ошибки CameraX.
     *
     * @param error Код ошибки из события `VideoRecordEvent.Finalize`.
     * @return Локализованное сообщение для пользователя.
     */
    private fun recordErrorText(error: Int) = when (error) {
        VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> getString(R.string.error_storage)
        VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE -> getString(R.string.error_camera)
        VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA -> getString(R.string.error_no_data)
        else -> getString(R.string.record_failed, error)
    }

    /**
     * Открывает CSV и запускает датчик ориентации и удержание мобильного соединения.
     *
     * `video_ms` во всех файлах считается от момента первого кадра, который находит
     * [onRecordStatus]. Датчик ориентации и удержание соединения работают только во время
     * записи: строке состояния они не нужны.
     *
     * @param prefix Путь к файлам записи без расширения.
     */
    private fun openLogs(prefix: String) {
        startEventNanos = SystemClock.elapsedRealtimeNanos()
        firstFrameNanos = Long.MAX_VALUE
        logsSynced = false
        locationLogger.log = CsvLog(File("$prefix.csv"), LocationLogger.HEADER)
        cellLogger.log = CsvLog(File("${prefix}_cells.csv"), cellLogger.header)
        imuLogger.log = CsvLog(File("${prefix}_imu.csv"), ImuLogger.HEADER)
        gnssLogger?.log = CsvLog(File("${prefix}_gnss.csv"), GnssLogger.HEADER)
        imuLogger.start()
        keepAlive?.start()
    }

    /**
     * CameraX запускает кодировщик только в момент старта, и первый кадр попадает в файл примерно
     * через 0,2 с после события Start. Поэтому момент первого кадра считаем по событиям Status:
     * кадр, после которого в ролике набралось [recordedNanos], снят не позже, чем пришло событие.
     * Значит, «время события минус длительность» не бывает раньше первого кадра, а минимум за
     * первую секунду почти убирает задержку кодировщика. Нулевую длительность пропускаем: такое
     * событие может прийти раньше первого кадра, например при сбое звука.
     *
     * @param recordedNanos Длительность видео, уже записанного кодировщиком, в наносекундах.
     */
    private fun onRecordStatus(recordedNanos: Long) {
        if (logsSynced || recordedNanos <= 0) return
        firstFrameNanos = minOf(firstFrameNanos, SystemClock.elapsedRealtimeNanos() - recordedNanos)
        if (recordedNanos >= SYNC_WINDOW_NANOS) syncLogs(firstFrameNanos)
    }

    /**
     * Собирает журналы телеметрии, открытые для текущей записи.
     *
     * @return Открытые CSV-журналы без отсутствующего GNSS-журнала release-сборки.
     */
    private fun openedLogs() =
        listOfNotNull(locationLogger.log, cellLogger.log, imuLogger.log, gnssLogger?.log)

    /**
     * Задаёт всем журналам общий момент первого кадра.
     *
     * @param firstFrame Момент первого кадра по часам `elapsedRealtimeNanos`.
     */
    private fun syncLogs(firstFrame: Long) {
        logsSynced = true
        openedLogs().forEach { it.start(firstFrame) }
    }

    /** Останавливает датчики и соединение, закрывает и отсоединяет журналы записи. */
    private fun closeLogs() {
        imuLogger.stop()
        keepAlive?.stop()
        openedLogs().forEach { it.close() }
        locationLogger.log = null
        cellLogger.log = null
        imuLogger.log = null
        gnssLogger?.log = null
    }

    /**
     * Вычисляет время первого кадра и записывает `_meta.json` для debug-сборки.
     *
     * @param prefix Путь к файлам записи без расширения.
     */
    private fun writeMeta(prefix: String) {
        val known = firstFrameNanos != Long.MAX_VALUE
        val delayMs = if (known) (firstFrameNanos - startEventNanos) / 1_000_000 else null
        val sinceFirstFrameMs = (SystemClock.elapsedRealtimeNanos() - firstFrameNanos) / 1_000_000
        val utcMs = if (known) System.currentTimeMillis() - sinceFirstFrameMs else null
        RecordingMeta.write(this, File("${prefix}_meta.json"), delayMs, utcMs)
    }

    /**
     * Включает или выключает кнопку записи и меняет её прозрачность.
     *
     * @param enabled Доступна ли кнопка для нажатия.
     */
    private fun setRecordEnabled(enabled: Boolean) {
        recordButton.isEnabled = enabled
        recordButton.alpha = if (enabled) 1f else 0.4f
    }

    /**
     * Показывает на кнопке красный круг для старта или квадрат для остановки.
     *
     * @param active Идёт ли запись сейчас.
     */
    private fun showRecording(active: Boolean) {
        recordButton.setImageResource(if (active) R.drawable.ic_stop else R.drawable.ic_record)
        recordButton.contentDescription =
            getString(if (active) R.string.record_stop else R.string.record_start)
        updateRecordingPanel()
    }

    /** Обновляет строки GPS, сети, вышек, отправки и панель текущей записи. */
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
        val cells = cellLogger.lastCount
        setRow(
            cellsView,
            getString(R.string.status_cells, cells),
            if (cells > 0) R.color.good else R.color.warn,
        )
        if (debugExtras) updateUploadRow()
        updateRecordingPanel()
    }

    /**
     * Строка «Отправка»: сколько записей ждёт очереди, а если очередь пуста — чем кончилась
     * отправка последней записи. Смотрим именно последнюю: WorkManager хранит упавшую задачу
     * около суток, и иначе ошибка висела бы, даже когда новые записи уже уходят.
     */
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
     * Заполняет строку состояния текстом и окрашивает её точку.
     *
     * @param view Строка состояния на экране.
     * @param text Текст строки.
     * @param color Идентификатор цвета точки: зелёного, жёлтого или красного.
     */
    private fun setRow(view: TextView, text: String, color: Int) {
        view.text = text
        view.compoundDrawableTintList = ColorStateList.valueOf(getColor(color))
    }

    /**
     * Объясняет отсутствие свежей точки GPS по состоянию приёмника и спутников.
     *
     * Подробности доступны только в debug-сборке, где собирается GNSS-телеметрия.
     *
     * @return Локализованный текст для строки GPS.
     */
    private fun gpsMissingText(): String {
        val gnss = gnssLogger ?: return getString(R.string.status_gps_none)
        if (!gnss.isGpsEnabled()) return getString(R.string.status_gps_off)
        val (used, visible) = gnss.freshCounts(GPS_MAX_AGE_MS)
            ?: return getString(R.string.status_gps_none)
        return getString(R.string.status_gps_sats, used, visible)
    }

    /**
     * Панель сверху: во время записи мигающая точка, таймер и размер файла, всегда — свободное
     * место. Когда места мало, оно желтеет, а потом краснеет. Таймер идёт по записанному видео:
     * если камера перестала отдавать кадры, он встанет, и это будет видно.
     */
    private fun updateRecordingPanel() {
        val active = recording != null
        recTimeView.visibility = if (active) View.VISIBLE else View.GONE
        if (active) {
            blinkOn = !blinkOn
            recTimeView.text = formatDuration(recordedNanos)
            recTimeView.compoundDrawableTintList = ColorStateList.valueOf(
                if (blinkOn) getColor(R.color.record) else Color.TRANSPARENT
            )
        }
        val free = StatFs(recordingsDir().path).availableBytes
        recInfoView.text = listOfNotNull(
            if (active) Formatter.formatShortFileSize(this, recordedBytes) else null,
            getString(R.string.free_space, Formatter.formatShortFileSize(this, free)),
        ).joinToString(" · ")
        recInfoView.setTextColor(
            getColor(
                when {
                    free < LOW_SPACE_BYTES -> R.color.bad
                    free < WARN_SPACE_BYTES -> R.color.warn
                    else -> android.R.color.white
                }
            )
        )
    }

    /**
     * Форматирует длительность видео для таймера записи.
     *
     * @param nanos Длительность в наносекундах.
     * @return Время как `MM:SS` либо `H:MM:SS`, если прошёл хотя бы час.
     */
    private fun formatDuration(nanos: Long): String {
        val seconds = nanos / 1_000_000_000
        val h = seconds / 3600
        val m = seconds % 3600 / 60
        val s = seconds % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.ROOT, "%02d:%02d", m, s)
    }

    private companion object {
        // С Android 12 точную геолокацию запрашивают вместе с приблизительной.
        val PERMISSIONS = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        val REQUIRED_PERMISSIONS = listOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )

        // Пресета 1440p в стабильной CameraX нет: пишем 4K, а если камера не умеет — 1080p.
        val VIDEO_QUALITY = QualitySelector.fromOrderedList(
            listOf(Quality.UHD, Quality.FHD),
            FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD),
        )

        // Сколько видео набрать, прежде чем зафиксировать момент первого кадра.
        const val SYNC_WINDOW_NANOS = 1_000_000_000L

        // Сеть присылает координаты реже GPS, поэтому и устаревшими их считаем позже.
        const val GPS_MAX_AGE_MS = 5_000L
        const val NETWORK_MAX_AGE_MS = 30_000L

        // Точка GPS зелёная, пока точность не хуже 20 м.
        const val GOOD_GPS_ACCURACY_M = 20

        // Пороги свободного места: 4K занимает около 20 ГБ в час.
        const val WARN_SPACE_BYTES = 2L * 1024 * 1024 * 1024
        const val LOW_SPACE_BYTES = 500L * 1024 * 1024
    }
}
