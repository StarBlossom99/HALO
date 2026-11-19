package com.lifecare.p_safety_solution

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 워치 설정 화면(HALO 시안 적용 때 예전 첫 화면을 옮김). 홈([MainActivity])을 길게 누르면 열린다.
 * 측정 상태 문구, '연동 시작/해제' 버튼, 앱 버전을 보이고, 디버그 빌드에서는 '화면 미리보기'([HaloPreviewActivity])를 연다.
 * 홈 워치 연동 화면의 '연동 시작'으로 열리면([EXTRA_AUTO_START]) 바로 권한을 받고 측정을 켠다.
 *
 * Status display + a single start/release toggle. The actual Samsung Health Sensor SDK connection
 * lives in [SamsungTrackingService] (a foreground service) so tracking survives the screen turning
 * off or this Activity being backgrounded.
 *
 *  - "연동 시작" -> grant BODY_SENSORS (+ ACTIVITY_RECOGNITION / POST_NOTIFICATIONS) if needed,
 *    then startForegroundService([SamsungTrackingService]). Only while it runs does the watch
 *    sample PPG/ACC/HR/temperature and relay to the phone.
 *  - "연동 해제" -> stopService(...). The service's onDestroy() unsets every tracker, disconnects
 *    the SDK, drops the battery receiver / message listener / flush timer -- nothing left running,
 *    so no battery drain and the phone can no longer reach the watch until it's started again.
 *
 * Permissions use the AndroidX Activity Result API (not ActivityCompat.requestPermissions +
 * onRequestPermissionsResult): on Wear OS the permission dialog can pause/recreate this Activity
 * (screen timeout, ambient), which drops a plain instance flag and makes the request look like it
 * "started but did nothing". The registered launcher below survives that and always delivers a
 * result. An empty/cancelled result is a retry, not a denial.
 */
class WatchSettingsActivity : AppCompatActivity(), SamsungHealthSensorManager.Listener {

    private lateinit var statusText: TextView
    private lateinit var toggleBtn: Button

    /** One automatic re-prompt per start attempt when something downstream reports a missing
     *  permission ("권한 없음") -- reset in [startTrackingService] and on a successful grant so a
     *  later genuine failure can prompt again, but a permanently-denied permission can't spin the
     *  dialog in a loop. */
    private var autoPermissionRetryUsed = false

    // Stage 1: BODY_SENSORS + ACTIVITY_RECOGNITION (+ POST_NOTIFICATIONS on 13+). NOTE the Samsung
    // READ_ADDITIONAL_HEALTH_DATA permission is `normal` protection -- granted at install, it never
    // shows a dialog, so don't expect a prompt for it. And BODY_SENSORS_BACKGROUND canNOT be in
    // this batch (OS rejects foreground+background body-sensors in one request) -- it's stage 2.
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        Log.i(TAG, "stage-1 permission result: $result")
        when {
            hasBodySensorsPermission() -> requestBackgroundSensorsThenStart()
            result.isEmpty() -> statusText.text = "권한 요청 취소됨\n다시 눌러주세요"
            else -> statusText.text = "신체 센서 권한 거부됨\n설정에서 허용 필요"
        }
    }

    // Stage 2: BODY_SENSORS_BACKGROUND, on its own, only after BODY_SENSORS is granted. Denial here
    // is non-fatal (foreground tracking still works) -- start the service either way.
    private val backgroundSensorsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        Log.i(TAG, "stage-2 BODY_SENSORS_BACKGROUND granted=$granted")
        autoPermissionRetryUsed = false
        startTrackingService()
    }

    private fun requestBackgroundSensorsThenStart() {
        val needsBackground = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, PERMISSION_BODY_SENSORS_BACKGROUND) != PackageManager.PERMISSION_GRANTED
        if (needsBackground) {
            statusText.text = "백그라운드 센서 권한 요청 중..."
            backgroundSensorsLauncher.launch(PERMISSION_BODY_SENSORS_BACKGROUND)
        } else {
            autoPermissionRetryUsed = false
            startTrackingService()
        }
    }

    /** Called when a service/SDK callback signals a permission problem while running. Re-launches
     *  the permission request once (guarded by [autoPermissionRetryUsed]) if BODY_SENSORS really
     *  is missing; a no-op when it's already granted (i.e. the failure was something else). */
    private fun rePromptForPermissionIfMissing() {
        if (hasBodySensorsPermission() || autoPermissionRetryUsed) return
        autoPermissionRetryUsed = true
        runOnUiThread {
            statusText.text = "권한 없음\n권한 재요청 중..."
            permissionLauncher.launch(requiredPermissions())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        statusText = findViewById(R.id.status_text)
        toggleBtn = findViewById(R.id.toggle_btn)
        findViewById<TextView>(R.id.version_text).text =
            runCatching { "v${packageManager.getPackageInfo(packageName, 0).versionName}" }.getOrDefault("")
        logPermissionState()
        // 10-4: 사용자가 측정을 켜 둔 채 서비스가 죽어 있으면(프로세스 종료 등) 앱을 여는 것만으로 되살린다.
        if (SamsungTrackingService.startIfEnabled(this, "activity open")) renderToggle(forceRunning = true)

        toggleBtn.setOnClickListener {
            if (SamsungTrackingService.isRunning) {
                stopTrackingService()
            } else {
                requestStart()
            }
        }

        // 디버그 빌드에서만 시안 화면 미리보기를 연다(아직 실제로 켜지 않은 화면도 예시 값으로 본다).
        findViewById<Button>(R.id.preview_btn).apply {
            visibility = if (HaloFeatures.isDebuggable(this@WatchSettingsActivity)) android.view.View.VISIBLE else android.view.View.GONE
            setOnClickListener { startActivity(Intent(this@WatchSettingsActivity, HaloPreviewActivity::class.java)) }
        }

        // 홈 워치 연동 화면의 '연동 시작'으로 열렸으면 바로 시작한다. 화면을 다시 만들 때(회전 등) 두 번 시작하지 않게 처음 한 번만.
        // 시작은 onResume에서 한다(여기서 켜면 onStart·onResume의 버튼 갱신이 서비스가 뜨기 전 상태로 되돌린다).
        autoStartPending = savedInstanceState == null && intent.getBooleanExtra(EXTRA_AUTO_START, false) && !SamsungTrackingService.isRunning
    }

    /** 권한이 있으면 측정을 켜고, 없으면 권한부터 요청한다. */
    // 홈에서 '연동 시작'으로 열려 아직 시작하지 않았는지([onResume]에서 한 번 시작한다).
    private var autoStartPending = false

    private fun requestStart() {
        if (hasBodySensorsPermission()) {
            startTrackingService()
        } else {
            statusText.text = "권한 요청 중..."
            permissionLauncher.launch(requiredPermissions())
        }
    }

    override fun onStart() {
        super.onStart()
        SamsungHealthSensorManager.addListener(this)
        renderToggle()
    }

    override fun onResume() {
        super.onResume()
        renderToggle()
        if (autoStartPending) {
            autoStartPending = false
            requestStart()
        }
    }

    override fun onStop() {
        SamsungHealthSensorManager.removeListener(this)
        super.onStop()
    }

    private fun startTrackingService() {
        autoPermissionRetryUsed = false
        // 10-4: '연동 시작'을 눌렀다는 의사를 남겨, 재부팅·프로세스 종료 뒤 되살리는 근거로 쓴다.
        TrackingPrefs.setEnabled(this, true)
        ContextCompat.startForegroundService(this, Intent(this, SamsungTrackingService::class.java))
        statusText.text = "연동 중\n데이터 송신"
        renderToggle(forceRunning = true)
    }

    private fun stopTrackingService() {
        // 10-4: '연동 해제'만 측정 의사를 지운다. 지운 뒤에는 재부팅·폰 메시지로 다시 켜지지 않는다.
        TrackingPrefs.setEnabled(this, false)
        stopService(Intent(this, SamsungTrackingService::class.java))
        statusText.text = "연동 해제됨\n센서 중지"
        renderToggle(forceRunning = false)
    }

    /** [forceRunning] covers the moment right after a start/stop call, before the service's
     *  onCreate/onDestroy has flipped [SamsungTrackingService.isRunning]. Swaps both the label
     *  and the pill color (blue "start" / red "stop", see btn_pill_start/stop.xml's doc) so the
     *  running state reads at a glance, same convention as a fitness watch's own record button. */
    private fun renderToggle(forceRunning: Boolean? = null) {
        val running = forceRunning ?: SamsungTrackingService.isRunning
        toggleBtn.text = if (running) "연동 해제" else "연동 시작"
        toggleBtn.setBackgroundResource(if (running) R.drawable.btn_pill_stop else R.drawable.btn_pill_start)
    }

    private fun requiredPermissions(): Array<String> = buildList {
        add(Manifest.permission.BODY_SENSORS)
        add(Manifest.permission.ACTIVITY_RECOGNITION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    private fun hasBodySensorsPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED

    /** Logs the grant state of every permission the Sensor SDK cares about -- run this and check
     *  logcat when a tracker keeps returning a permission error. READ_ADDITIONAL_HEALTH_DATA is
     *  `normal` protection: it should read GRANTED with no dialog ever; if it's DENIED the Health
     *  Sensor Service / framework on this watch isn't providing it and the SDK can't be fixed
     *  app-side. */
    private fun logPermissionState() {
        listOf(
            Manifest.permission.BODY_SENSORS,
            PERMISSION_BODY_SENSORS_BACKGROUND,
            Manifest.permission.ACTIVITY_RECOGNITION,
            "com.samsung.android.hardware.sensormanager.permission.READ_ADDITIONAL_HEALTH_DATA",
        ).forEach { perm ->
            val granted = ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
            Log.i(TAG, "perm ${if (granted) "GRANTED " else "DENIED  "} $perm")
        }
    }

    override fun onConnected() {
        runOnUiThread { statusText.text = "연결됨\nPPG/ACC/HR 수신 중" }
    }

    override fun onDisconnected() {
        runOnUiThread { statusText.text = "연결 종료" }
    }

    override fun onConnectionFailed(message: String) {
        // Keep the toggle showing its real state -- an error must never leave the user without a
        // way to stop or retry.
        runOnUiThread {
            statusText.text = "연결 실패\n$message"
            renderToggle()
        }
        rePromptForPermissionIfMissing()
    }

    override fun onTrackerError(tracker: String, error: String) {
        runOnUiThread {
            statusText.text = "$tracker 오류: $error"
            renderToggle()
        }
        rePromptForPermissionIfMissing()
    }

    companion object {
        // 홈의 '측정 켜기'로 열렸는지. 참이면 열리자마자 측정을 켠다.
        const val EXTRA_AUTO_START = "autoStart"

        private const val TAG = "PSafetyWatchMain"

        // String literal rather than Manifest.permission.BODY_SENSORS_BACKGROUND so the reference
        // is harmless on the minSdk-30 devices where the constant's API (33) doesn't exist yet --
        // it's only ever passed to the launcher behind an SDK_INT >= TIRAMISU guard.
        private const val PERMISSION_BODY_SENSORS_BACKGROUND = "android.permission.BODY_SENSORS_BACKGROUND"
    }
}
