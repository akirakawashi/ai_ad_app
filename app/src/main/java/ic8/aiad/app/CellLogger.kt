package ic8.aiad.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/**
 * Вышки, которые видит телефон: обслуживающая (`registered` = 1) и соседние. У соседних модем
 * обычно знает только PCI, частоту и сигнал, остальные поля остаются пустыми.
 *
 * `ta` — timing advance, расстояние до вышки: в LTE шаг около 78 м, в GSM около 550 м. Телефон
 * отдаёт его только при активном соединении. Сети 5G и CDMA пока не пишем.
 *
 * При [extended] добавляются колонки `rsrq` и `rssnr` (качество сигнала и SINR в дБ), они есть
 * только у LTE.
 */
class CellLogger(private val context: Context, private val extended: Boolean) {

    val header = if (extended) "$BASE_HEADER,rsrq,rssnr" else BASE_HEADER

    // Новый файл должен получить и тот ответ модема, который уже видели до старта записи.
    var log: CsvLog? = null
        set(value) {
            field = value
            lastStampNanos = 0L
        }

    /** Сколько вышек из тех, что пишем в файл, было в последнем ответе модема. */
    var lastCount = 0
        private set

    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val hasRadio = context.packageManager.hasSystemFeature(
        if (Build.VERSION.SDK_INT >= 33) PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS
        else PackageManager.FEATURE_TELEPHONY
    )
    private var requestId = 0
    private var requestedAtNanos = 0L // 0 — запроса в работе нет
    private var lastStampNanos = 0L

    /** Запрашивает у модема свежий список обслуживающих и соседних вышек. */
    @SuppressLint("MissingPermission") // вызывается только после проверки доступа к геолокации
    fun poll() {
        if (!hasRadio) return
        // Модем иногда не отвечает вовсе. Новый запрос шлём, если прошлый завершился
        // или висит дольше пяти секунд.
        val now = SystemClock.elapsedRealtimeNanos()
        if (requestedAtNanos != 0L && now - requestedAtNanos < 5_000_000_000L) return
        requestedAtNanos = now
        // Поздний ответ на брошенный запрос не должен снимать отметку со свежего.
        val id = ++requestId
        telephony.requestCellInfoUpdate(
            ContextCompat.getMainExecutor(context),
            object : TelephonyManager.CellInfoCallback() {
                /**
                 * Принимает ответ модема и передаёт поддерживаемые типы вышек в журнал.
                 *
                 * @param cellInfo Вышки из ответа модема.
                 */
                override fun onCellInfo(cellInfo: List<CellInfo>) {
                    if (id == requestId) requestedAtNanos = 0L
                    onCells(cellInfo)
                }

                /**
                 * Освобождает запрос после ошибки модема, чтобы следующий опрос мог повториться.
                 *
                 * @param errorCode Код ошибки Android Telephony.
                 * @param detail Причина ошибки, если модем её передал.
                 */
                override fun onError(errorCode: Int, detail: Throwable?) {
                    if (id == requestId) requestedAtNanos = 0L
                }
            },
        )
    }

    /**
     * Отбрасывает неподдерживаемые и повторные данные модема, затем пишет свежие вышки.
     *
     * @param cellInfo Вышки из ответа модема.
     */
    private fun onCells(cellInfo: List<CellInfo>) {
        val cells = cellInfo.filter { it is CellInfoLte || it is CellInfoWcdma || it is CellInfoGsm }
        lastCount = cells.size
        // Модем может снова отдать прошлый кэш: у него то же время, писать его второй раз незачем.
        val stamp = cells.firstOrNull()?.stampNanos ?: return
        if (stamp == lastStampNanos) return
        lastStampNanos = stamp
        cells.forEach { write(it) }
    }

    /**
     * Преобразует одну вышку LTE, WCDMA или GSM в строку CSV.
     *
     * @param cell Вышка, которую нужно записать.
     */
    private fun write(cell: CellInfo) {
        val out = log ?: return
        val serving = if (cell.isRegistered) 1 else 0
        val row: List<Any?> = when (cell) {
            is CellInfoLte -> {
                val id = cell.cellIdentity
                val signal = cell.cellSignalStrength
                listOf(
                    "lte", serving, id.mccString, id.mncString, id.tac.known, id.ci.known,
                    id.pci.known, id.earfcn.known, signal.dbm.known, signal.timingAdvance.known,
                ) + extras(signal.rsrq.known, signal.rssnr.known)
            }
            is CellInfoWcdma -> {
                val id = cell.cellIdentity
                listOf(
                    "wcdma", serving, id.mccString, id.mncString, id.lac.known, id.cid.known,
                    id.psc.known, id.uarfcn.known, cell.cellSignalStrength.dbm.known, null,
                ) + extras(null, null)
            }
            is CellInfoGsm -> {
                val id = cell.cellIdentity
                val signal = cell.cellSignalStrength
                listOf(
                    "gsm", serving, id.mccString, id.mncString, id.lac.known, id.cid.known,
                    id.bsic.known, id.arfcn.known, signal.dbm.known, signal.timingAdvance.known,
                ) + extras(null, null)
            }
            else -> return
        }
        out.write(cell.stampNanos, *row.toTypedArray())
    }

    /**
     * Добавляет расширенные показатели LTE, когда они включены для debug-сборки.
     *
     * @param rsrq Качество принятого сигнала или `null`, если модем его не сообщил.
     * @param rssnr Отношение сигнал/шум или `null`, если модем его не сообщил.
     * @return Два расширенных значения либо пустой список.
     */
    private fun extras(rsrq: Int?, rssnr: Int?): List<Int?> =
        if (extended) listOf(rsrq, rssnr) else emptyList()

    private companion object {
        // lac_tac — TAC в LTE и LAC в остальных; pci — PCI в LTE, PSC в WCDMA, BSIC в GSM.
        const val BASE_HEADER = "type,registered,mcc,mnc,lac_tac,cid,pci,arfcn,dbm,ta"
    }
}

/** Неизвестное значение модем отдаёт как `Int.MAX_VALUE`, в CSV оно становится пустым полем. */
private val Int.known: Int?
    get() = takeIf { it != CellInfo.UNAVAILABLE }

/** Время замера по часам elapsedRealtime. Замена `timestampMillis` есть только с Android 11. */
private val CellInfo.stampNanos: Long
    @Suppress("DEPRECATION") get() = timeStamp
