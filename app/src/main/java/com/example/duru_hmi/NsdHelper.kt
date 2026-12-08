package com.example.duru_hmi

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer

/**
 * mDNS 로 로봇(app_bridge `_robot._tcp`)을 찾는다.
 *
 * 장오토와 다름: 장오토는 처음 찾은 주소 하나로 멈춘다. 그러면 로봇이 틀린 주소(부팅 때 127.0.1.1)를 알렸거나
 * 핸드폰이 네트워크를 바꾸면 앱을 다시 켤 때까지 못 붙는다 (2026-12-08). 그래서
 * - 연결 안 된 동안은 계속 찾고, [RESTART_MS] 동안 못 찾으면 탐색을 다시 시작한다. 연결되면 멈춘다 (배터리)
 * - 루프백·링크로컬·IPv6 는 버리고, 여러 주소면 핸드폰과 같은 대역 IPv4 를 고른다
 */
class NsdHelper(context: Context) {
    private val tag = "NsdHelper"

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val handler = Handler(Looper.getMainLooper())
    private var multicastLock: WifiManager.MulticastLock? = null

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var discoveryStartedAt = 0L
    @Volatile private var resolving = false
    private var onRobotFound: ((String, Int) -> Unit)? = null

    private val superviseRunnable = object : Runnable {
        override fun run() {
            supervise()
            handler.postDelayed(this, SUPERVISE_MS)
        }
    }

    /**
     * 탐색 시작. 연결이 끊길 때마다 알아서 다시 찾는다.
     * @param callback 찾은 로봇의 IPv4 주소·포트 (메인 스레드에서 불림, 연결 안 됐을 때만)
     */
    fun startDiscovery(callback: (String, Int) -> Unit) {
        onRobotFound = callback
        handler.removeCallbacks(superviseRunnable)
        handler.post(superviseRunnable)
    }

    /** 탐색을 완전히 멈춘다 (액티비티 종료). */
    fun stopDiscovery() {
        handler.removeCallbacks(superviseRunnable)
        stopNsd()
        onRobotFound = null
    }

    /** 연결 안 됨 → 찾기 (오래 못 찾으면 다시 시작), 연결됨 → 멈춤. */
    private fun supervise() {
        if (CommandState.connected) {
            if (discoveryListener != null) {
                AppLogger.log("NSD: 연결됨 — 탐색 멈춤")
                stopNsd()
            }
            return
        }
        val running = discoveryListener != null
        if (running && SystemClock.elapsedRealtime() - discoveryStartedAt < RESTART_MS) return
        if (running) {
            AppLogger.log("NSD: ${RESTART_MS / 1000} s 동안 못 찾음 — 탐색 다시 시작")
            stopNsd()
        }
        startNsd()
    }

    private fun startNsd() {
        if (multicastLock == null) {
            multicastLock = wifiManager.createMulticastLock("NsdHelperLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        resolving = false
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d(tag, "Service discovery started")
                AppLogger.log("NSD: Discovery started")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                Log.d(tag, "Service found: ${service.serviceName}")
                AppLogger.log("NSD: Found service ${service.serviceName}")
                // Using contains to be more robust across Android versions (some add a trailing dot)
                if (service.serviceType.contains(Config.SERVICE_TYPE) && !resolving) {
                    resolving = true
                    resolveService(service)
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                AppLogger.log("NSD: Service lost: ${service.serviceName}")
            }

            override fun onDiscoveryStopped(regType: String) {
                Log.i(tag, "Discovery stopped: $regType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                AppLogger.log("NSD: Start discovery failed (code $errorCode)")
                // 다음 supervise 에서 다시 시작 (이 listener 는 등록 안 됐으니 stop 하지 않는다)
                handler.post { if (discoveryListener === this) discoveryListener = null }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(tag, "Stop discovery failed: Error code: $errorCode")
            }
        }
        discoveryListener = listener
        discoveryStartedAt = SystemClock.elapsedRealtime()
        try {
            nsdManager.discoverServices(Config.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            AppLogger.log("NSD: discoverServices 오류 ${e.message}")
            discoveryListener = null
        }
    }

    private fun stopNsd() {
        discoveryListener?.let {
            try {
                nsdManager.stopServiceDiscovery(it)
            } catch (e: Exception) {
                Log.e(tag, "Error stopping discovery", e)
            }
        }
        discoveryListener = null
        resolving = false
        multicastLock?.let {
            if (it.isHeld) it.release()
        }
        multicastLock = null
    }

    private fun resolveService(service: NsdServiceInfo) {
        AppLogger.log("NSD: Resolving compatible service...")
        try {
            nsdManager.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    AppLogger.log("NSD: Resolve failed (code $errorCode)")
                    resolving = false
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    resolving = false
                    val all = addressesOf(serviceInfo)
                    val hostIp = pickAddress(all)
                    AppLogger.log("NSD: Resolved ${all.mapNotNull { it.hostAddress }} → $hostIp, Port: ${serviceInfo.port}")
                    if (hostIp != null) {
                        val port = serviceInfo.port
                        // 메인 스레드에서 확인한다: 그 사이 (핫스팟 주소 등으로) 붙었으면 늦게 온 결과로 멀쩡한 연결을 끊지 않는다
                        handler.post {
                            if (CommandState.connected) AppLogger.log("NSD: 이미 연결됨 — $hostIp 무시")
                            else onRobotFound?.invoke(hostIp, port)
                        }
                    }
                    // 쓸 주소가 없으면 탐색을 이어 간다 (supervise 가 다시 시작)
                }
            })
        } catch (e: Exception) {
            AppLogger.log("NSD: resolveService 오류 ${e.message}")
            resolving = false
        }
    }

    @Suppress("DEPRECATION")
    private fun addressesOf(info: NsdServiceInfo): List<InetAddress> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) info.hostAddresses
        else listOfNotNull(info.host)

    companion object {
        private const val SUPERVISE_MS = 2000L
        private const val RESTART_MS = 15_000L

        /** 쓸 수 있는 IPv4 중 핸드폰과 같은 대역을 먼저, 없으면 첫 번째. 없으면 null. */
        fun pickAddress(addrs: List<InetAddress>): String? {
            val v4 = addrs.filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress }
            if (v4.isEmpty()) return null
            val local = localIpv4Networks()
            val same = v4.firstOrNull { a -> local.any { (ip, prefix) -> sameNetwork(a, ip, prefix) } }
            return (same ?: v4.first()).hostAddress
        }

        private fun localIpv4Networks(): List<Pair<Inet4Address, Int>> = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }
                .mapNotNull { ia -> (ia.address as? Inet4Address)?.let { it to ia.networkPrefixLength.toInt() } }
        } catch (e: Exception) {
            emptyList()
        }

        private fun sameNetwork(a: Inet4Address, b: Inet4Address, prefix: Int): Boolean {
            if (prefix !in 1..32) return false
            val mask = -1 shl (32 - prefix)
            val x = ByteBuffer.wrap(a.address).int
            val y = ByteBuffer.wrap(b.address).int
            return (x and mask) == (y and mask)
        }
    }
}
