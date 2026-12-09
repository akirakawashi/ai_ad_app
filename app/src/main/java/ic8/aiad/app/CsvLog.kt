package ic8.aiad.app

import android.os.SystemClock
import android.util.Log
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.Locale

/**
 * Пишет координаты в CSV. Колонка `video_ms` сохраняет имя для совместимости с бэкендом
 * и содержит миллисекунды от начала записи.
 */
class CsvLog(val file: File, header: String, val startedNanos: Long) : Closeable {

    private var writer: BufferedWriter? = null
    private var lastFlushNanos = startedNanos
    var failed = false
        private set

    init {
        try {
            val out = Files.newBufferedWriter(
                file.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )
            writer = out
            out.write("video_ms,$header")
            out.newLine()
            out.flush()
        } catch (e: IOException) {
            failed = true
            Log.e(TAG, "Не удалось открыть $file", e)
            close()
        }
    }

    /**
     * Записывает точку, полученную во время записи, и периодически сбрасывает буфер на диск.
     *
     * @param eventNanos Время события по часам `elapsedRealtimeNanos`.
     * @param values Значения колонок после `video_ms`.
     */
    fun write(eventNanos: Long, vararg values: Any?) {
        if (eventNanos < startedNanos) return
        val out = writer ?: return
        try {
            out.write(((eventNanos - startedNanos) / 1_000_000).toString())
            for (value in values) {
                out.write(",")
                out.write(value?.toString() ?: "")
            }
            out.newLine()
            // На диск сбрасываем раз в секунду: при падении теряется не больше секунды данных.
            val now = SystemClock.elapsedRealtimeNanos()
            if (now - lastFlushNanos >= 1_000_000_000L) {
                out.flush()
                lastFlushNanos = now
            }
        } catch (e: IOException) {
            failed = true
            Log.e(TAG, "Запись в $file остановлена", e)
            close()
        }
    }

    /** Закрывает файл и отмечает ошибку, если буфер сохранить не удалось. */
    override fun close() {
        val out = writer ?: return
        writer = null
        try {
            out.close()
        } catch (e: IOException) {
            failed = true
            Log.e(TAG, "Не удалось закрыть $file", e)
        }
    }

    private companion object {
        const val TAG = "CsvLog"
    }
}

/**
 * Форматирует число с точкой, чтобы русская локаль не сломала CSV запятой.
 *
 * @param digits Число знаков после точки.
 * @return Строка с заданной точностью и точкой как десятичным разделителем.
 */
fun Double.csv(digits: Int): String = String.format(Locale.ROOT, "%.${digits}f", this)

/**
 * Форматирует `Float` для CSV по тем же правилам, что и [Double.csv].
 *
 * @param digits Число знаков после точки.
 * @return Строка с заданной точностью и точкой как десятичным разделителем.
 */
fun Float.csv(digits: Int): String = toDouble().csv(digits)
