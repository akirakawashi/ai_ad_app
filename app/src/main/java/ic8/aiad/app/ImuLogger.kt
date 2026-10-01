package ic8.aiad.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

/**
 * Ориентация телефона примерно 20 раз в секунду, кватернионом. По ней бэкенд видит повороты
 * машины, когда GPS нет. Датчик считает по гироскопу и акселерометру без компаса: в машине
 * компас сбивает металл.
 */
class ImuLogger(context: Context) : SensorEventListener {

    var log: CsvLog? = null

    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val quaternion = FloatArray(4)

    /** Запускает получение кватерниона ориентации с частотой около 20 Гц. */
    fun start() {
        sensor?.let { manager.registerListener(this, it, SAMPLING_PERIOD_US) }
    }

    /** Останавливает получение данных датчика ориентации. */
    fun stop() = manager.unregisterListener(this)

    /**
     * Преобразует вектор вращения в кватернион и записывает его в CSV.
     *
     * @param event Новое измерение датчика ориентации.
     */
    override fun onSensorChanged(event: SensorEvent) {
        val out = log ?: return
        SensorManager.getQuaternionFromVector(quaternion, event.values)
        val (w, x, y, z) = quaternion
        out.write(event.timestamp, w.csv(5), x.csv(5), y.csv(5), z.csv(5))
    }

    /**
     * Принимает изменение точности датчика; журналу оно не требуется.
     *
     * @param sensor Датчик, точность которого изменилась, или `null`.
     * @param accuracy Новая точность по шкале Android Sensor API.
     */
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        const val HEADER = "qw,qx,qy,qz"

        private const val SAMPLING_PERIOD_US = 50_000
    }
}
