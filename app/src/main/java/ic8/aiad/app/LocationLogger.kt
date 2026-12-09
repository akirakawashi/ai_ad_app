package ic8.aiad.app

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.core.location.LocationListenerCompat
import kotlin.math.roundToInt

/**
 * Координаты от GPS и от сети (вышки и Wi-Fi) пишутся раздельно, источник — в колонке `source`.
 * Fused для этого не годится: он смешивает источники и при подмене GPS сам верит ложной точке.
 */
class LocationLogger(context: Context) {

    var log: CsvLog? = null

    private val manager = context.getSystemService(LocationManager::class.java)
    private val lastFix = mutableMapOf<String, Location>()
    private val listeners = PROVIDERS.associateWith { LocationListenerCompat { onLocation(it) } }

    /** Запускает получение координат от доступных GPS- и сетевого провайдеров. */
    @SuppressLint("MissingPermission") // вызывается только после проверки доступа к геолокации
    fun start() {
        for ((provider, listener) in listeners) {
            if (provider in manager.allProviders) {
                manager.requestLocationUpdates(provider, 1000L, 0f, listener, Looper.getMainLooper())
            }
        }
    }

    /** Останавливает получение координат от всех провайдеров. */
    fun stop() {
        listeners.values.forEach(manager::removeUpdates)
    }

    /**
     * Проверяет, включён ли GPS в системных настройках.
     *
     * @return true, если GPS-провайдер включён.
     */
    fun isGpsEnabled(): Boolean = manager.isProviderEnabled(LocationManager.GPS_PROVIDER)

    /**
     * Возвращает точность свежей точки выбранного источника.
     *
     * @param provider Имя провайдера координат, например `gps` или `network`.
     * @param maxAgeMs Максимальный возраст точки в миллисекундах.
     * @return Точность в метрах или `null`, если свежей точки нет.
     */
    fun freshAccuracy(provider: String, maxAgeMs: Long): Int? {
        val fix = lastFix[provider] ?: return null
        val ageMs = (SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos) / 1_000_000
        return if (ageMs <= maxAgeMs) fix.accuracy.roundToInt() else null
    }

    /**
     * Запоминает новую точку провайдера и записывает её координаты и точность в CSV.
     *
     * @param location Новая точка от GPS- или сетевого провайдера.
     */
    private fun onLocation(location: Location) {
        val provider = location.provider ?: return
        lastFix[provider] = location
        log?.write(
            location.elapsedRealtimeNanos,
            provider,
            location.time,
            location.latitude.csv(7),
            location.longitude.csv(7),
            if (location.hasAccuracy()) location.accuracy.csv(1) else null,
            if (location.hasSpeed()) location.speed.csv(2) else null,
            if (location.hasBearing()) location.bearing.csv(1) else null,
        )
    }

    companion object {
        const val HEADER = "source,utc_ms,lat,lon,accuracy_m,speed_mps,bearing_deg"

        private val PROVIDERS = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
    }
}
