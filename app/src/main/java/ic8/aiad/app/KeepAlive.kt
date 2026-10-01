package ic8.aiad.app

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Держит мобильное соединение активным, пока идёт запись. Без трафика модем через несколько
 * секунд засыпает и перестаёт отдавать timing advance. Раз в 5 секунд отправляем DNS-запрос
 * через сотовую сеть, даже если телефон подключён к Wi-Fi. Имя каждый раз новое, чтобы запрос
 * не остался в кэше. Ответ не нужен: соединение будит сам запрос, это около сотни байт.
 *
 * Только для отладочной сборки: разрешения на сеть объявлены в `src/debug/AndroidManifest.xml`.
 */
class KeepAlive(context: Context) {

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var executor: ScheduledExecutorService? = null

    @Volatile
    private var cellular: Network? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        /**
         * Запоминает сотовую сеть, через которую можно будить модем.
         *
         * @param network Доступная сотовая сеть.
         */
        override fun onAvailable(network: Network) {
            cellular = network
        }

        /**
         * Убирает сотовую сеть, когда Android сообщает о её потере.
         *
         * @param network Потерянная сеть.
         */
        override fun onLost(network: Network) {
            if (cellular == network) cellular = null
        }
    }

    /** Запрашивает сотовую сеть и запускает периодические DNS-запросы. */
    @SuppressLint("MissingPermission") // CHANGE_NETWORK_STATE есть только в отладочной сборке
    fun start() {
        if (executor != null) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivity.requestNetwork(request, callback)
        executor = Executors.newSingleThreadScheduledExecutor().apply {
            scheduleWithFixedDelay(::ping, 0, PERIOD_SECONDS, TimeUnit.SECONDS)
        }
    }

    /** Останавливает DNS-запросы и освобождает сотовую сеть. */
    fun stop() {
        val running = executor ?: return
        executor = null
        running.shutdownNow()
        connectivity.unregisterNetworkCallback(callback)
        cellular = null
    }

    /** Отправляет через сотовую сеть DNS-запрос с уникальным именем. */
    private fun ping() {
        val network = cellular ?: return
        try {
            network.getAllByName("ka${System.nanoTime()}.example.com")
        } catch (_: IOException) {
            // Такого имени нет, ошибка ожидаемая.
        }
    }

    private companion object {
        const val PERIOD_SECONDS = 5L
    }
}
