package com.safeshift.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SOS를 누른 때의 위치를 한 번 찾는다(9단계). 위도·경도만 쓴다(2026-11-12 팀 결정, 정확도·측정 시각은 두지 않음).
 *
 * 예전 앱은 Flutter `geolocator`로 위치를 찾은 뒤에 SOS를 보냈지만, 새 앱은 SOS를 먼저 보내고(통보 지연 3초) 위치는 찾는 대로
 * 같은 outbox로 따로 보낸다(docs/step-plan.md 9단계 설계). 그래서 outbox가 있는 네이티브에서 찾는다. 화면이 닫혀도 이어지고,
 * 새 Flutter 플러그인을 더하지 않아도 된다.
 *
 * - 방금(2분 안) 잡힌 위치가 있으면 그것을 바로 쓴다.
 * - 없으면 fused(Android 12+) → GPS → 네트워크 순서로 켜진 제공자에서 새 위치를 한 번 받는다. [TIMEOUT_MS] 안에 못 받으면 포기한다.
 * - 권한이 없거나 위치 서비스가 꺼져 있으면 바로 null이다. 권한은 SOS 화면이 미리 요청한다.
 */
object SosLocator {
    private const val TAG = "SosLocator"

    // 새 위치를 기다리는 최대 시간. 값과 이유는 SosRules에 둔다('찾는 중'이 멈췄는지 판정에도 쓰므로).
    const val TIMEOUT_MS = SosRules.LOCATE_TIMEOUT_MS

    // 이보다 최근에 잡힌 위치는 새로 찾지 않고 쓴다. 작업자가 SOS를 누를 즈음의 위치로 볼 수 있는 시간이다.
    private const val FRESH_MS = 120_000L

    private val main = Handler(Looper.getMainLooper())

    /** 위치 권한(정밀 또는 대략)이 있는지. */
    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /**
     * 위치를 한 번 찾아 [callback]으로 준다(찾지 못하면 null). 콜백은 한 번만, 메인 스레드에서 불린다.
     */
    @SuppressLint("MissingPermission") // hasPermission으로 먼저 확인한다.
    fun locate(context: Context, callback: (Location?) -> Unit) {
        val done = AtomicBoolean(false)
        val finish: (Location?) -> Unit = { location ->
            if (done.compareAndSet(false, true)) main.post { callback(location) }
        }
        if (!hasPermission(context)) {
            Log.i(TAG, "no location permission")
            finish(null)
            return
        }
        val manager = context.getSystemService(LocationManager::class.java)
        if (manager == null || !manager.isLocationEnabled) {
            Log.i(TAG, "location service off")
            finish(null)
            return
        }
        val providers = providersOf(manager)
        if (providers.isEmpty()) {
            finish(null)
            return
        }
        // 방금 잡힌 위치가 있으면 기다리지 않는다.
        val now = System.currentTimeMillis()
        val fresh = providers.mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
            .filter { now - it.time in 0..FRESH_MS }
            .maxByOrNull { it.time }
        if (fresh != null) {
            finish(fresh)
            return
        }
        val provider = providers.first()
        val cancel = CancellationSignal()
        main.postDelayed({
            cancel.cancel()
            finish(null)
        }, TIMEOUT_MS)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                manager.getCurrentLocation(provider, cancel, context.mainExecutor) { finish(it) }
            } else {
                // Android 10 이하(이 앱은 Android 13+를 쓰지만 minSdk 때문에 남김).
                @Suppress("DEPRECATION")
                manager.requestSingleUpdate(provider, LocationListener { finish(it) }, Looper.getMainLooper())
            }
        } catch (e: Exception) {
            Log.w(TAG, "location request failed", e)
            finish(null)
        }
    }

    /** 켜져 있는 위치 제공자를 쓰고 싶은 순서로 준다. */
    private fun providersOf(manager: LocationManager): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
        add(LocationManager.GPS_PROVIDER)
        add(LocationManager.NETWORK_PROVIDER)
    }.filter { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }
}
