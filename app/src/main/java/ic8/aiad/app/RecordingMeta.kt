package ic8.aiad.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.TelephonyManager
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Описание записи в `_meta.json`: телефон, SIM-карта, версия приложения и насколько первый
 * кадр отстал от события Start. Без него по файлам не понять, каким телефоном и в какой сети
 * снята запись.
 */
object RecordingMeta {

    private const val TAG = "RecordingMeta"

    /**
     * [firstFrameDelayMs] — на сколько первый кадр пришёл позже события Start,
     * [firstFrameUtcMs] — время первого кадра по часам телефона.
     */
    fun write(context: Context, file: File, firstFrameDelayMs: Long?, firstFrameUtcMs: Long?) {
        val telephony = context.getSystemService(TelephonyManager::class.java)
        val json = JSONObject()
            .put("app_version", appVersion(context))
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
            // На устройстве без SIM-карты эти методы могут бросить исключение, а не вернуть пустоту.
            .put("sim_operator", safe { telephony.simOperator })
            .put("sim_operator_name", safe { telephony.simOperatorName })
            .put("network_operator", safe { telephony.networkOperator })
            .put("network_operator_name", safe { telephony.networkOperatorName })
            .put("first_frame_delay_ms", firstFrameDelayMs)
            .put("first_frame_utc_ms", firstFrameUtcMs)
        try {
            file.writeText(json.toString(2))
        } catch (e: IOException) {
            Log.e(TAG, "Не удалось записать $file", e)
        }
    }

    private fun appVersion(context: Context): String? {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0)
        }
        return info.versionName
    }

    private fun safe(read: () -> String?): String? = try {
        read()
    } catch (_: RuntimeException) {
        null
    }
}
