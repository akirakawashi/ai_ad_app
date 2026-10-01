package ic8.aiad.app

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssStatus
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Состояние спутников примерно раз в секунду. По нему видно, почему нет GPS: спутников нет
 * (помещение или глушение), они видны, но координат нет, или GPS выключен в телефоне.
 *
 * `visible` — спутники, сигнал которых приёмник сейчас ловит, `used` — те, по которым он
 * считает координаты. `cn0_top4` — средний сигнал четырёх самых сильных, дБ·Гц: под открытым
 * небом обычно 35–45, ниже 25 координаты уже не определяются. Строки `started`, `stopped` и
 * `first_fix` отмечают включение и выключение приёмника и первое определение координат,
 * у последней в `ttff_ms` время до него.
 */
class GnssLogger(context: Context) {

    var log: CsvLog? = null

    private val manager = context.getSystemService(LocationManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var lastUsed = 0
    private var lastVisible = 0
    private var lastStatusNanos = 0L

    private val callback = object : GnssStatus.Callback() {
        /** Записывает включение спутникового приёмника. */
        override fun onStarted() = event("started")

        /** Записывает выключение спутникового приёмника. */
        override fun onStopped() = event("stopped")

        /**
         * Записывает первое определение координат после запуска приёмника.
         *
         * @param ttffMillis Время от запуска приёмника до первой точки в миллисекундах.
         */
        override fun onFirstFix(ttffMillis: Int) = event("first_fix", ttffMillis)

        /**
         * Передаёт новое состояние спутников в обработчик журнала.
         *
         * @param status Текущее состояние видимых и используемых спутников.
         */
        override fun onSatelliteStatusChanged(status: GnssStatus) = onStatus(status)
    }

    /** Регистрирует обработчик состояния спутников. */
    @SuppressLint("MissingPermission") // вызывается только после проверки доступа к геолокации
    fun start() {
        manager.registerGnssStatusCallback(callback, handler)
    }

    /** Снимает обработчик состояния спутников. */
    fun stop() = manager.unregisterGnssStatusCallback(callback)

    /**
     * Проверяет, включён ли GPS-провайдер в настройках телефона.
     *
     * @return `true`, если GPS-провайдер включён.
     */
    fun isGpsEnabled() = manager.isProviderEnabled(LocationManager.GPS_PROVIDER)

    /**
     * Возвращает свежие количества используемых и видимых спутников.
     *
     * @param maxAgeMs Максимальный возраст состояния спутников в миллисекундах.
     * @return Пара «используется, видно» или `null`, если свежих данных нет.
     */
    fun freshCounts(maxAgeMs: Long): Pair<Int, Int>? {
        if (lastStatusNanos == 0L) return null
        val ageMs = (SystemClock.elapsedRealtimeNanos() - lastStatusNanos) / 1_000_000
        return if (ageMs <= maxAgeMs) lastUsed to lastVisible else null
    }

    /**
     * Считает спутники по созвездиям и записывает строку текущего состояния.
     *
     * @param status Состояние спутников от Android GNSS API.
     */
    private fun onStatus(status: GnssStatus) {
        val now = SystemClock.elapsedRealtimeNanos()
        val visible = IntArray(CONSTELLATIONS.size)
        val used = IntArray(CONSTELLATIONS.size)
        val signals = mutableListOf<Float>()
        var totalUsed = 0
        for (i in 0 until status.satelliteCount) {
            val cn0 = status.getCn0DbHz(i)
            val inFix = status.usedInFix(i)
            if (cn0 > 0f) signals += cn0
            if (inFix) totalUsed++
            val k = CONSTELLATIONS.indexOf(status.getConstellationType(i))
            if (k >= 0) {
                if (cn0 > 0f) visible[k]++
                if (inFix) used[k]++
            }
        }
        lastUsed = totalUsed
        lastVisible = signals.size
        lastStatusNanos = now

        val top4 = signals.sortedDescending().take(4)
        log?.write(
            now, "status", signals.size, totalUsed,
            if (top4.isEmpty()) null else top4.average().csv(1),
            visible[0], used[0], visible[1], used[1], visible[2], used[2], visible[3], used[3],
            null,
        )
    }

    /**
     * Записывает служебное событие спутникового приёмника.
     *
     * @param name Имя события: `started`, `stopped` или `first_fix`.
     * @param ttffMs Время до первой точки или `null` для остальных событий.
     */
    private fun event(name: String, ttffMs: Int? = null) {
        log?.write(SystemClock.elapsedRealtimeNanos(), name, *arrayOfNulls<Any>(11), ttffMs)
    }

    companion object {
        const val HEADER = "event,visible,used,cn0_top4,gps_vis,gps_used,glo_vis,glo_used," +
            "gal_vis,gal_used,bds_vis,bds_used,ttff_ms"

        private val CONSTELLATIONS = listOf(
            GnssStatus.CONSTELLATION_GPS,
            GnssStatus.CONSTELLATION_GLONASS,
            GnssStatus.CONSTELLATION_GALILEO,
            GnssStatus.CONSTELLATION_BEIDOU,
        )
    }
}
