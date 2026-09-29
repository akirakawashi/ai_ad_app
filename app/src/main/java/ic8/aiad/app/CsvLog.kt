package ic8.aiad.app

import android.os.SystemClock
import android.util.Log
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * CSV рядом с видео. Первая колонка каждой строки — `video_ms`, позиция в ролике: время события
 * по часам elapsedRealtime минус момент первого кадра. Этот момент становится известен примерно
 * через секунду после старта (см. [start]), до тех пор строки копятся в памяти. Событие, снятое
 * раньше первого кадра, получает отрицательное значение.
 *
 * Ошибка записи, например когда кончилось место, останавливает только этот файл. Падать нельзя:
 * CameraX не успел бы закрыть MP4, и видео потом не открылось бы.
 */
class CsvLog(private val file: File, header: String) : Closeable {

    private var writer: BufferedWriter? = null
    private var startNanos: Long? = null
    private val pending = mutableListOf<Pair<Long, Array<out Any?>>>()
    private var lastFlushNanos = 0L

    init {
        try {
            val out = file.bufferedWriter()
            writer = out
            out.write("video_ms,$header")
            out.newLine()
            out.flush()
        } catch (e: IOException) {
            Log.e(TAG, "Не удалось открыть $file", e)
            close()
        }
    }

    /** Задаёт момент первого кадра и дописывает строки, накопленные до него. */
    fun start(firstFrameNanos: Long) {
        if (startNanos != null) return
        startNanos = firstFrameNanos
        pending.forEach { (eventNanos, values) -> writeRow(eventNanos, values) }
        pending.clear()
    }

    fun write(eventNanos: Long, vararg values: Any?) {
        if (writer == null) return
        if (startNanos == null) pending.add(eventNanos to values) else writeRow(eventNanos, values)
    }

    private fun writeRow(eventNanos: Long, values: Array<out Any?>) {
        val out = writer ?: return
        val start = startNanos ?: return
        try {
            out.write(((eventNanos - start) / 1_000_000).toString())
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
            Log.e(TAG, "Запись в $file остановлена", e)
            close()
        }
    }

    override fun close() {
        val out = writer ?: return
        writer = null
        try {
            out.close()
        } catch (e: IOException) {
            Log.e(TAG, "Не удалось закрыть $file", e)
        }
    }

    private companion object {
        const val TAG = "CsvLog"
    }
}

/** Число с точкой: `format` в русской локали поставил бы запятую и сломал CSV. */
fun Double.csv(digits: Int): String = String.format(Locale.ROOT, "%.${digits}f", this)

fun Float.csv(digits: Int): String = toDouble().csv(digits)
