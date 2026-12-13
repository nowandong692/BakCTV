package com.bakctv.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/** 박CTV 촬영 화면 (앱 전용). 실제 촬영·전송은 StreamService 가 한다. */
class MainActivity : Activity() {

    private lateinit var preview: SurfaceViewRenderer
    private lateinit var placeholder: TextView
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var talkBadge: TextView
    private lateinit var code: EditText
    private lateinit var codeCheck: TextView
    private lateinit var startStop: Button
    private lateinit var flip: Button
    private lateinit var mic: Button
    private lateinit var invertBtn: Button
    private lateinit var motionBtn: Button
    private lateinit var recordBtn: Button
    private lateinit var lowLightBtn: Button
    private lateinit var boostBtn: Button
    private lateinit var denoiseBtn: Button

    private lateinit var updater: AppUpdater
    private var previewAttached = false
    private var askedStorage = false
    private var visible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        preview = findViewById(R.id.preview)
        placeholder = findViewById(R.id.placeholder)
        status = findViewById(R.id.status)
        detail = findViewById(R.id.detail)
        talkBadge = findViewById(R.id.talkBadge)
        code = findViewById(R.id.code)
        codeCheck = findViewById(R.id.codeCheck)
        startStop = findViewById(R.id.startStop)
        flip = findViewById(R.id.flip)
        mic = findViewById(R.id.mic)
        invertBtn = findViewById(R.id.invert)
        motionBtn = findViewById(R.id.motion)
        recordBtn = findViewById(R.id.record)
        lowLightBtn = findViewById(R.id.lowLight)
        boostBtn = findViewById(R.id.boost)
        denoiseBtn = findViewById(R.id.denoise)

        val prefs = getSharedPreferences("bakctv", MODE_PRIVATE)
        code.setText(prefs.getString("code", ""))
        code.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = checkCode()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })

        startStop.setOnClickListener {
            if (StreamService.latestStatus.running) stopStreaming() else startStreaming()
        }
        flip.setOnClickListener { StreamService.current?.switchCamera() }
        mic.setOnClickListener { StreamService.current?.toggleMic() }
        invertBtn.setOnClickListener { StreamService.current?.toggleInvert() }
        motionBtn.setOnClickListener { StreamService.current?.cycleMotion() }
        recordBtn.setOnClickListener { StreamService.current?.toggleRecord() }
        lowLightBtn.setOnClickListener { StreamService.current?.cycleLowLight() }
        boostBtn.setOnClickListener { StreamService.current?.cycleBoost() }
        denoiseBtn.setOnClickListener { StreamService.current?.toggleDenoise() }
        // 업데이트: 앱을 열 때 자동 확인(6시간에 한 번) + 버전 글자를 누르면 바로 확인
        updater = AppUpdater(this)
        val versionInfo = findViewById<TextView>(R.id.versionInfo)
        versionInfo.text = "버전 1.${updater.currentVersion} · 업데이트 확인"
        versionInfo.setOnClickListener { updater.check(quiet = false) }
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("lastUpdateCheck", 0) > 6 * 3600_000L) {
            prefs.edit().putLong("lastUpdateCheck", now).apply()
            updater.check(quiet = true)
        }

        findViewById<Button>(R.id.openWeb).setOnClickListener {
            // 저장된 방 코드를 쓰도록, 지금 입력칸의 코드가 올바르면 먼저 저장
            val c = code.text.toString().trim()
            if (c.isNotEmpty() && RoomCode.problem(c) == null) prefs.edit().putString("code", c).apply()
            startActivity(Intent(this, ViewerActivity::class.java))
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        StreamService.statusListener = { render(it) }
        render(StreamService.latestStatus)
    }

    override fun onResume() {
        super.onResume()
        updater.resumeIfPending()   // '이 출처 허용' 설정에서 돌아온 경우 설치 이어가기
        checkBackground()           // 설정에서 돌아오면 다시 점검
    }

    // ---------------------------------------------------------------- 백그라운드 실행 점검

    private enum class BgProblem { BATTERY, RESTRICTED, NOTIFICATION }

    /** 화면을 끄면 촬영이 멈출 수 있는 설정 찾기 */
    private fun backgroundProblems(): List<BgProblem> {
        val out = mutableListOf<BgProblem>()
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) out += BgProblem.BATTERY
        if (Build.VERSION.SDK_INT >= 28 && (getSystemService(ACTIVITY_SERVICE) as ActivityManager).isBackgroundRestricted) {
            out += BgProblem.RESTRICTED
        }
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) out += BgProblem.NOTIFICATION
        return out
    }

    private fun checkBackground() {
        val box = findViewById<View>(R.id.bgWarnBox)
        val problems = backgroundProblems()
        if (problems.isEmpty()) { box.visibility = View.GONE; return }
        val lines = mutableListOf("⚠ 화면을 끄면 촬영이 멈출 수 있어요")
        if (BgProblem.RESTRICTED in problems) lines += "• 백그라운드 사용이 제한되어 있어요"
        if (BgProblem.BATTERY in problems) lines += "• 배터리 최적화가 켜져 있어요"
        if (BgProblem.NOTIFICATION in problems) lines += "• 알림이 꺼져 있어요 (촬영 중 표시가 안 보여요)"
        if (Build.MANUFACTURER.equals("samsung", ignoreCase = true)) {
            lines += "삼성: 설정 → 배터리(디바이스 케어) → 백그라운드 사용 제한 → '절전 예외 앱'에 박CTV 추가도 해 주세요"
        }
        findViewById<TextView>(R.id.bgWarnText).text = lines.joinToString("\n")
        findViewById<Button>(R.id.bgWarnFix).setOnClickListener { fixBackground(problems.first()) }
        box.visibility = View.VISIBLE
    }

    @SuppressLint("BatteryLife")
    private fun fixBackground(p: BgProblem) {
        try {
            when (p) {
                BgProblem.BATTERY -> startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
                BgProblem.RESTRICTED -> {
                    Toast.makeText(this, "배터리 → '백그라운드 사용 제한'을 해제해 주세요", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
                BgProblem.NOTIFICATION -> startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                )
            }
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    override fun onStop() {
        // 화면이 꺼지면 미리보기만 끈다 (촬영·전송은 서비스에서 계속)
        visible = false
        detachPreview()
        StreamService.statusListener = null
        super.onStop()
    }

    // ---------------------------------------------------------------- 시작/종료

    private fun startStreaming() {
        val c = code.text.toString().trim()
        RoomCode.problem(c)?.let { Toast.makeText(this, it, Toast.LENGTH_SHORT).show(); return }
        getSharedPreferences("bakctv", MODE_PRIVATE).edit().putString("code", c).apply()
        if (!hasMediaPermissions()) { askPermissions(); return }
        if (Build.VERSION.SDK_INT <= 28 && !askedStorage &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            askedStorage = true
            askPermissions(); return
        }
        ContextCompat.startForegroundService(
            this, Intent(this, StreamService::class.java).putExtra(StreamService.EXTRA_CODE, c)
        )
        askBatteryExemptionOnce()
    }

    private fun stopStreaming() {
        stopService(Intent(this, StreamService::class.java))
    }

    // ---------------------------------------------------------------- 화면 갱신

    private fun render(s: StreamService.Status) {
        val running = s.running
        code.isEnabled = !running
        flip.isEnabled = running
        mic.isEnabled = running
        invertBtn.isEnabled = running
        invertBtn.text = if (s.inverted) "🎨 반전 켜짐" else "🎨 색상 반전"
        startStop.text = if (running) "■ 촬영 종료" else "● 이 기기로 촬영하기"
        if (running) startStop.isEnabled = true
        mic.text = if (s.micOn) "🎤 소리 켜짐" else "🔇 소리 꺼짐"
        status.text = when {
            running -> "● " + s.text
            s.text.isNotEmpty() -> s.text
            else -> "대기 중"
        }
        motionBtn.isEnabled = running
        motionBtn.text = "👁 감지: " + MotionDetector.LABELS[s.motionLevel.coerceIn(0, 3)]
        recordBtn.isEnabled = running
        lowLightBtn.isEnabled = running
        boostBtn.isEnabled = running
        denoiseBtn.isEnabled = running
        lowLightBtn.text = "🌙 저조도: " + when (s.lowLight) {
            1 -> "밝게"
            2 -> if (s.manualSupported) "최대" else "최대(미지원)"
            else -> "끔"
        }
        boostBtn.text = "☀ 밝기: " + arrayOf("끔", "약", "강")[s.boost.coerceIn(0, 2)]
        denoiseBtn.text = if (s.denoise) "✨ 노이즈: 줄임" else "✨ 노이즈: 끔"
        recordBtn.text = if (s.recordOn) "📼 자동 녹화: 켜짐" else "📼 자동 녹화: 꺼짐"
        detail.text = if (!running) "" else buildString {
            append("시청 ${s.viewers}명")
            if (s.recording) append("   ● 녹화 중")
            if (s.motionActive) append("   ⚠ 움직임 감지 중!")
            else if (s.lastMotionAt > 0) append("   마지막 감지 " +
                java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.KOREA).format(java.util.Date(s.lastMotionAt)))
            if (!s.recording && s.lastSaved != null) append("\n저장됨: 갤러리 > 박CTV > ${s.lastSaved}")
        }
        detail.setTextColor(if (s.motionActive) 0xFFFF6B6B.toInt() else 0xFFCCCCCC.toInt())
        talkBadge.visibility = if (s.talking) View.VISIBLE else View.GONE
        placeholder.visibility = if (running) View.GONE else View.VISIBLE
        if (running && visible) attachPreview() else detachPreview()
        if (previewAttached) preview.setMirror(s.frontCamera)
        if (!running) checkCode()
        styleStartStop(running)
    }

    private fun checkCode() {
        if (StreamService.latestStatus.running) { codeCheck.text = ""; return }
        val c = code.text.toString().trim()
        val p = if (c.isEmpty()) "방 코드를 입력하세요" else RoomCode.problem(c)
        codeCheck.text = if (p == null) "✔ 사용할 수 있는 코드예요" else "⚠ $p"
        codeCheck.setTextColor(if (p == null) 0xFF30A46C.toInt() else 0xFFF2A33A.toInt())
        startStop.isEnabled = p == null
        styleStartStop(false)
    }

    /** 촬영 시작(초록) / 촬영 종료(빨강) / 누를 수 없음(회색) 으로 색 구분 */
    private fun styleStartStop(running: Boolean) {
        val color = when {
            running -> 0xFFE5484D.toInt()            // 빨강: 촬영 종료
            startStop.isEnabled -> 0xFF30A46C.toInt() // 초록: 촬영 시작
            else -> 0xFF4A4A4A.toInt()               // 회색: 방 코드를 먼저 입력
        }
        startStop.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
        startStop.setTextColor(if (startStop.isEnabled) 0xFFFFFFFF.toInt() else 0xFF9A9A9A.toInt())
    }

    // SurfaceViewRenderer 는 화면(Surface)이 만들어지기 '전에' init 해야 그려짐.
    // 그래서 숨겨 둔 상태에서 init → 그다음에 보이게 해서 화면이 새로 만들어지도록 함
    private fun attachPreview() {
        if (previewAttached) return
        val ctx = StreamService.current?.eglContext() ?: return
        preview.init(ctx, null)
        preview.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        StreamService.addPreview(preview)
        preview.visibility = View.VISIBLE
        previewAttached = true
    }

    private fun detachPreview() {
        if (!previewAttached) return
        StreamService.removePreview(preview)
        preview.visibility = View.GONE   // 화면을 먼저 없앤 뒤 정리
        preview.release()
        previewAttached = false
    }

    // ---------------------------------------------------------------- 권한

    private fun hasMediaPermissions() =
        listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun askPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        // 안드로이드 9 이하(갤럭시 S8): 녹화 영상을 갤러리에 저장하려면 필요
        if (Build.VERSION.SDK_INT <= 28) perms += Manifest.permission.WRITE_EXTERNAL_STORAGE
        requestPermissions(perms.toTypedArray(), REQ_PERMS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        if (hasMediaPermissions()) startStreaming()
        else Toast.makeText(this, "카메라와 마이크 권한이 있어야 촬영할 수 있어요.", Toast.LENGTH_LONG).show()
    }

    /** 배터리 최적화 예외 요청 (처음 한 번만) */
    @SuppressLint("BatteryLife")
    private fun askBatteryExemptionOnce() {
        val prefs = getSharedPreferences("bakctv", MODE_PRIVATE)
        if (prefs.getBoolean("askedBattery", false)) return
        prefs.edit().putBoolean("askedBattery", true).apply()
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Exception) { }
        }
    }

    companion object {
        private const val REQ_PERMS = 1
    }
}
