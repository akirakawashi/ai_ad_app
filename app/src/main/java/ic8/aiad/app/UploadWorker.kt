package ic8.aiad.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Отправляет CSV и JSON одной записи на отладочный сервер `ai_ad_debug_server`. Видео не
 * отправляется, файлы с телефона не удаляются.
 *
 * Задача ждёт сеть. При обрыве, ответе 5xx, 408 или 429 она повторяется с растущей паузой.
 * После каждого файла SHA-256 сверяется с тем, что насчитал сервер, и при расхождении отправка
 * тоже повторяется. Остальные ответы 4xx — ошибка настройки вроде неверного токена: повторять
 * бессмысленно, и задача завершается с ошибкой, которая видна в строке «Отправка».
 */
class UploadWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    /**
     * Отправляет все найденные файлы записи и выбирает итог задачи WorkManager.
     *
     * @return Успех, повтор или необратимая ошибка отправки.
     */
    override fun doWork(): Result {
        val prefix = inputData.getString(KEY_PREFIX) ?: return Result.failure()
        val recordingId = File(prefix).name
        val device = deviceId(applicationContext)
        var retry = false
        for (suffix in SUFFIXES) {
            val file = File(prefix + suffix)
            if (!file.isFile) continue
            when (val outcome = send(file, device, recordingId)) {
                Outcome.Sent -> Unit
                Outcome.Retry -> retry = true
                is Outcome.Rejected -> {
                    val error = Data.Builder().putString(KEY_ERROR, outcome.reason).build()
                    return Result.failure(error)
                }
            }
        }
        return if (retry) Result.retry() else Result.success()
    }

    /**
     * Отправляет один файл и сверяет его SHA-256 с ответом сервера.
     *
     * @param file Локальный CSV- или JSON-файл.
     * @param device Идентификатор телефона в пути сервера.
     * @param recordingId Идентификатор записи в пути сервера.
     * @return Результат отправки: успех, повтор или отказ сервера.
     */
    private fun send(file: File, device: String, recordingId: String): Outcome {
        val base = BuildConfig.DEBUG_SERVER_URL.trimEnd('/')
        val url = URL("$base/api/v1/recordings/$device/$recordingId/files/${file.name}")
        val connection = url.openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "PUT"
            connection.doOutput = true
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setFixedLengthStreamingMode(file.length())
            connection.setRequestProperty("Authorization", "Bearer ${BuildConfig.DEBUG_SERVER_TOKEN}")
            connection.setRequestProperty("Content-Type", contentType(file))
            val digest = MessageDigest.getInstance("SHA-256")
            DigestOutputStream(connection.outputStream, digest).use { output ->
                file.inputStream().use { it.copyTo(output) }
            }
            val code = connection.responseCode
            when {
                code in 200..299 -> {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    val serverSha = JSONObject(body).getJSONObject("data").getString("sha256")
                    if (serverSha == digest.digest().toHex()) Outcome.Sent else Outcome.Retry
                }
                code == 408 || code == 429 || code >= 500 -> Outcome.Retry
                else -> {
                    val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }
                    Log.e(TAG, "Сервер отклонил ${file.name}: HTTP $code $detail")
                    Outcome.Rejected("HTTP $code")
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Не удалось отправить ${file.name}, повторим", e)
            Outcome.Retry
        } catch (e: JSONException) {
            Log.w(TAG, "Непонятный ответ сервера на ${file.name}, повторим", e)
            Outcome.Retry
        } finally {
            connection.disconnect()
        }
    }

    private sealed interface Outcome {
        data object Sent : Outcome
        data object Retry : Outcome
        data class Rejected(val reason: String) : Outcome
    }

    companion object {
        const val TAG_UPLOAD = "upload"
        const val KEY_ERROR = "error"

        private const val TAG = "UploadWorker"
        private const val TAG_RECORDING_PREFIX = "recording:"
        private const val KEY_PREFIX = "prefix"
        private const val TIMEOUT_MS = 30_000

        // Всё, что пишет запись, кроме видео.
        private val SUFFIXES = listOf(".csv", "_cells.csv", "_imu.csv", "_gnss.csv", "_meta.json")

        /** Отправка есть только в debug-сборке, где в local.properties заданы адрес и токен. */
        val isConfigured: Boolean
            get() = BuildConfig.DEBUG_SERVER_URL.isNotEmpty() &&
                BuildConfig.DEBUG_SERVER_TOKEN.isNotEmpty()

        /**
         * Ставит в очередь отправку записи с заменой прежней задачи для того же имени.
         *
         * @param context Контекст приложения для доступа к WorkManager.
         * @param prefix Путь к файлам записи без расширения.
         */
        fun enqueue(context: Context, prefix: String) {
            val request = OneTimeWorkRequest.Builder(UploadWorker::class.java)
                .setInputData(Data.Builder().putString(KEY_PREFIX, prefix).build())
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG_UPLOAD)
                .addTag(TAG_RECORDING_PREFIX + File(prefix).name)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork("upload-${File(prefix).name}", ExistingWorkPolicy.REPLACE, request)
        }

        /**
         * Находит имя записи, которую отправляет задача, например `20260929_110615`.
         *
         * Имена содержат время старта, поэтому при сравнении строк последняя запись оказывается
         * наибольшей.
         *
         * @param info Состояние задачи WorkManager с тегом записи.
         * @return Имя записи или пустая строка, если нужного тега нет.
         */
        fun recordingOf(info: WorkInfo): String =
            info.tags.firstOrNull { it.startsWith(TAG_RECORDING_PREFIX) }
                ?.removePrefix(TAG_RECORDING_PREFIX)
                .orEmpty()

        /**
         * Выбирает MIME-тип по расширению файла телеметрии.
         *
         * @param file CSV- или JSON-файл записи.
         * @return `application/json` для JSON, иначе `text/csv`.
         */
        private fun contentType(file: File) =
            if (file.name.endsWith(".json")) "application/json" else "text/csv"

        /**
         * Собирает имя папки телефона из производителя, модели и начала ANDROID_ID.
         *
         * Сервер пускает только латиницу, цифры, «.», «_» и «-»; пример результата —
         * `realme-RMX2063-1a2b3c4d`.
         *
         * @param context Контекст приложения для чтения ANDROID_ID.
         * @return Безопасный идентификатор телефона длиной не более 64 символов.
         */
        @SuppressLint("HardwareIds") // нужен стабильный номер телефона, а не рекламный
        private fun deviceId(context: Context): String {
            val androidId = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ANDROID_ID
            ).orEmpty().take(8)
            return "${Build.MANUFACTURER}-${Build.MODEL}-$androidId"
                .replace(Regex("[^A-Za-z0-9_.-]"), "-")
                .trimStart('-', '.', '_')
                .take(64)
                .ifEmpty { "phone" }
        }

        /**
         * Преобразует байты хэша в шестнадцатеричную строку.
         *
         * @return Строка из двух шестнадцатеричных символов на каждый байт.
         */
        private fun ByteArray.toHex() =
            joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }
}
