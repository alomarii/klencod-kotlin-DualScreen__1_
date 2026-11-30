package com.dualscreen.player

import android.Manifest
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.ExoPlayer
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import java.io.File
import kotlin.math.abs

@androidx.annotation.OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {

    companion object { const val SERVICE_ID = "com.dualscreen.player.SERVICE" }

    private lateinit var conn: ConnectionsClient
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var root: FrameLayout
    private lateinit var menu: LinearLayout
    private lateinit var statusTv: TextView
    private lateinit var tv: TextureView
    private lateinit var controls: LinearLayout
    private lateinit var seek: SeekBar
    private lateinit var playBtn: Button
    private var player: ExoPlayer? = null

    private var isHost = false
    private var isLeft = false            // الهاتف الأيسر في الشاشة المدمجة؟
    private var endpoint: String? = null
    private var clockOffset = 0L          // وقت المضيف - وقت هذا الهاتف
    private var bestRtt = Long.MAX_VALUE
    private val hostUris = mutableListOf<Uri>()
    private val clientFiles = mutableMapOf<Int, File>()
    private val metas = mutableMapOf<Long, Int>()
    private val filePayloads = mutableMapOf<Long, Payload>()
    private val done = mutableSetOf<Long>()
    private var total = 0
    private var got = 0
    private var curIdx = 0
    private var loadedIdx = -1
    private var vw = 0f
    private var vh = 0f
    private var startRunnable: Runnable? = null
    private var tick = 0
    private var dragging = false
    private var requested = false
    private var audioSplit = false        // ستيريو مقسوم بين الهاتفين
    private var gapDp = 0                 // الفجوة بين الشاشتين (dp)
    private val mixer = ChannelMixingAudioProcessor()

    private fun now() = SystemClock.elapsedRealtime()

    // ---------------- الأذونات والاختيار ----------------
    private var afterPerms: (() -> Unit)? = null
    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { r -> if (r.values.all { it }) afterPerms?.invoke() else status("الأذونات مطلوبة لتعمل الخاصية") }

    private val pickVideos = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        hostUris.clear(); hostUris.addAll(uris)
        total = hostUris.size
        isHost = true; isLeft = true
        startHost()
    }

    private fun perms(): List<String> {
        val l = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            l += Manifest.permission.BLUETOOTH_ADVERTISE
            l += Manifest.permission.BLUETOOTH_CONNECT
            l += Manifest.permission.BLUETOOTH_SCAN
        }
        if (Build.VERSION.SDK_INT >= 33) l += Manifest.permission.NEARBY_WIFI_DEVICES
        if (Build.VERSION.SDK_INT <= 32) l += Manifest.permission.ACCESS_FINE_LOCATION
        return l
    }

    private fun ensurePerms(next: () -> Unit) {
        afterPerms = next
        permLauncher.launch(perms().toTypedArray())
    }

    // ---------------- الواجهة ----------------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        conn = Nearby.getConnectionsClient(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        setContentView(root)
        WindowInsetsControllerCompat(window, root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        filesDir.listFiles()?.forEach { it.delete() }
        buildViews()
        showMainMenu()
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> relayout() }
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        textSize = 18f
        setOnClickListener { onClick() }
    }

    private fun buildViews() {
        tv = TextureView(this).apply { visibility = View.GONE }
        root.addView(tv, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.LEFT))

        menu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 24, 48, 24)
        }
        statusTv = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
        }
        root.addView(menu, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xAA000000.toInt())
            setPadding(16, 8, 16, 8)
            visibility = View.GONE
        }
        playBtn = button("▶") { onPlayPause() }
        seek = SeekBar(this)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(s: SeekBar?) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar?) {
                dragging = false
                val pos = (s?.progress ?: 0).toLong()
                val p = player ?: return
                if (p.isPlaying) startPlayback(curIdx, pos)
                else { p.seekTo(pos); send("PAUSE|$pos") }
            }
        })
        controls.addView(button("⏮") { if (curIdx > 0) startPlayback(curIdx - 1, 0) })
        controls.addView(playBtn)
        controls.addView(button("⏭") { if (curIdx + 1 < total) startPlayback(curIdx + 1, 0) })
        controls.addView(seek, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val gapTv = TextView(this).apply { setTextColor(Color.WHITE); text = "الفجوة 0" }
        fun changeGap(d: Int) {
            gapDp = (gapDp + d).coerceIn(0, 80)
            gapTv.text = "الفجوة $gapDp"
            send("GAP|$gapDp")
            relayout()
        }
        controls.addView(button("−") { changeGap(-2) })
        controls.addView(gapTv)
        controls.addView(button("+") { changeGap(2) })
        controls.addView(button("⇄") {
            isLeft = !isLeft
            send("SIDE|" + if (isLeft) "R" else "L")
            relayout()
            if (audioSplit) {
                applyMixer(); loadedIdx = -1
                val p = player
                if (p != null && p.mediaItemCount > 0) {
                    if (p.isPlaying) startPlayback(curIdx, p.currentPosition)
                    else send("PAUSE|${p.currentPosition}")
                }
            }
        })
        root.addView(controls, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        tv.setOnClickListener {
            if (isHost) controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
    }

    private fun showMainMenu() {
        menu.removeAllViews()
        statusTv.text = "اجعل الهاتفين بجانب بعضهما (أفقياً)\nالهاتف الأول = مضيف (على اليسار)، الثاني = عميل (على اليمين)"
        menu.addView(statusTv)
        menu.addView(button("مضيف: اختيار الفيديوهات") {
            ensurePerms { pickVideos.launch(arrayOf("video/*")) }
        })
        menu.addView(button("عميل: الاتصال بالمضيف") {
            ensurePerms { startClient() }
        })
        menu.visibility = View.VISIBLE
    }

    private fun status(t: String) = ui.post { statusTv.text = t }

    // ---------------- الاتصال ----------------
    private fun startHost() {
        status("بانتظار الهاتف الثاني...\nافتح التطبيق عليه واضغط (عميل)")
        conn.startAdvertising(
            Build.MODEL, SERVICE_ID, connCb,
            AdvertisingOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build()
        ).addOnFailureListener { status("فشل بدء الاستضافة: ${it.message}") }
    }

    private fun startClient() {
        isHost = false; isLeft = false; requested = false
        status("جارٍ البحث عن المضيف...")
        conn.startDiscovery(
            SERVICE_ID,
            object : EndpointDiscoveryCallback() {
                override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
                    if (requested) return
                    requested = true
                    conn.requestConnection(Build.MODEL, id, connCb)
                        .addOnFailureListener { requested = false; status("فشل الاتصال: ${it.message}") }
                }
                override fun onEndpointLost(id: String) {}
            },
            DiscoveryOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build()
        ).addOnFailureListener { status("فشل البحث: ${it.message}") }
    }

    private val connCb = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            conn.acceptConnection(id, payloadCb)
        }
        override fun onConnectionResult(id: String, r: ConnectionResolution) {
            if (r.status.isSuccess) {
                endpoint = id
                conn.stopAdvertising(); conn.stopDiscovery()
                onConnected()
            } else { requested = false; status("فشل الاتصال، أعد المحاولة") }
        }
        override fun onDisconnected(id: String) {
            endpoint = null
            ui.post { player?.pause(); status("انقطع الاتصال"); menu.visibility = View.VISIBLE }
        }
    }

    private fun send(s: String) {
        val ep = endpoint ?: return
        conn.sendPayload(ep, Payload.fromBytes(s.toByteArray()))
    }

    private fun onConnected() {
        if (isHost) {
            status("تم الاتصال، جارٍ نقل الفيديوهات للهاتف الثاني...")
            got = 0
            send("COUNT|$total")
            val ep = endpoint ?: return
            hostUris.forEachIndexed { i, u ->
                try {
                    val pfd = contentResolver.openFileDescriptor(u, "r") ?: return@forEachIndexed
                    val pl = Payload.fromFile(pfd)
                    send("FILE|${pl.id}|$i")
                    conn.sendPayload(ep, pl)
                } catch (e: Exception) { status("تعذر قراءة الفيديو رقم ${i + 1}") }
            }
        } else {
            status("تم الاتصال، جارٍ استلام الفيديوهات...")
            bestRtt = Long.MAX_VALUE
            repeat(12) { i -> ui.postDelayed({ send("PING|${now()}") }, i * 150L) }
        }
    }

    // ---------------- الرسائل والملفات ----------------
    private val payloadCb = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, p: Payload) {
            when (p.type) {
                Payload.Type.BYTES -> p.asBytes()?.let { ui.post { handleMsg(String(it)) } }
                Payload.Type.FILE -> ui.post { filePayloads[p.id] = p; tryFinish(p.id) }
            }
        }
        override fun onPayloadTransferUpdate(id: String, u: PayloadTransferUpdate) {
            if (isHost) return
            ui.post {
                if (u.status == PayloadTransferUpdate.Status.SUCCESS) {
                    done.add(u.payloadId); tryFinish(u.payloadId)
                } else if (u.status == PayloadTransferUpdate.Status.IN_PROGRESS && u.totalBytes > 0) {
                    status("جارٍ الاستلام... ${u.bytesTransferred * 100 / u.totalBytes}%  (${clientFiles.size}/$total)")
                }
            }
        }
    }

    private fun tryFinish(pid: Long) {
        if (isHost || pid !in done || pid !in metas || pid !in filePayloads) return
        val idx = metas.remove(pid) ?: return
        val pl = filePayloads.remove(pid) ?: return
        done.remove(pid)
        Thread {
            try {
                val f = File(filesDir, "v$idx")
                val pfd = pl.asFile()!!.asParcelFileDescriptor()
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { inp ->
                    f.outputStream().use { out -> inp.copyTo(out) }
                }
                ui.post {
                    clientFiles[idx] = f
                    send("GOT|$idx")
                    status(if (clientFiles.size >= total) "تم استلام كل الفيديوهات.\nبانتظار المضيف..."
                    else "تم استلام ${clientFiles.size}/$total")
                }
            } catch (e: Exception) { status("خطأ أثناء حفظ الفيديو: ${e.message}") }
        }.start()
    }

    private fun handleMsg(m: String) {
        val a = m.split("|")
        when (a[0]) {
            "COUNT" -> total = a[1].toInt()
            "FILE" -> { metas[a[1].toLong()] = a[2].toInt(); tryFinish(a[1].toLong()) }
            "GOT" -> {
                got++
                status("الهاتف الثاني استلم $got/$total")
                if (got >= total) {
                    menu.removeAllViews()
                    statusTv.text = "الهاتف الثاني جاهز ✔"
                    menu.addView(statusTv)
                    val ab = button("الصوت: المضيف فقط") {}
                    ab.setOnClickListener {
                        audioSplit = !audioSplit
                        ab.text = if (audioSplit) "الصوت: ستيريو مقسوم (يسار/يمين)" else "الصوت: المضيف فقط"
                    }
                    menu.addView(ab)
                    menu.addView(button("ابدأ العرض") {
                        send("AUDIO|${if (audioSplit) 1 else 0}")
                        send("START")
                        showPlayer()
                    })
                }
            }
            "PING" -> send("PONG|${a[1]}|${now()}")
            "PONG" -> {
                val rtt = now() - a[1].toLong()
                if (rtt < bestRtt) { bestRtt = rtt; clockOffset = a[2].toLong() + rtt / 2 - now() }
            }
            "SIDE" -> {
                isLeft = a[1] == "L"
                if (audioSplit) { applyMixer(); loadedIdx = -1 }
                relayout()
            }
            "GAP" -> { gapDp = a[1].toInt(); relayout() }
            "AUDIO" -> audioSplit = a[1] == "1"
            "START" -> showPlayer()
            "PLAY" -> playAt(a[1].toInt(), a[2].toLong(), a[3].toLong() - clockOffset)
            "PAUSE" -> pauseAt(a[1].toLong())
            "SYNC" -> player?.let { p ->
                if (p.isPlaying) {
                    val hostNow = now() + clockOffset
                    val exp = a[2].toLong() + (hostNow - a[1].toLong())
                    val diff = p.currentPosition - exp
                    when {
                        abs(diff) > 200 -> { p.seekTo(exp); p.setPlaybackSpeed(1f) }
                        abs(diff) > 25 -> p.setPlaybackSpeed(if (diff > 0) 0.97f else 1.03f)
                        else -> p.setPlaybackSpeed(1f)
                    }
                }
            }
        }
    }

    // ---------------- المشغل ----------------
    private fun showPlayer() {
        menu.visibility = View.GONE
        tv.visibility = View.VISIBLE
        if (isHost) controls.visibility = View.VISIBLE
        if (player == null) {
            val p = buildPlayer()
            p.setVideoTextureView(tv)
            if (!isHost && !audioSplit) p.volume = 0f
            p.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(v: VideoSize) {
                    vw = v.width * v.pixelWidthHeightRatio
                    vh = v.height.toFloat()
                    relayout()
                }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED && isHost) {
                        if (curIdx + 1 < total) startPlayback(curIdx + 1, 0)
                        else { p.pause(); send("PAUSE|${p.currentPosition}") }
                    }
                }
            })
            player = p
            ui.post(ticker)
        }
        relayout()
    }

    private val ticker = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (isHost) {
                if (!dragging) {
                    seek.max = p.duration.coerceAtLeast(1L).toInt()
                    seek.progress = p.currentPosition.toInt()
                }
                playBtn.text = if (p.isPlaying) "⏸" else "▶"
                if (p.isPlaying && tick % 2 == 0) send("SYNC|${now()}|${p.currentPosition}")
            }
            tick++
            ui.postDelayed(this, 500)
        }
    }

    private fun applyMixer() {
        if (!audioSplit) return
        val coeffs = if (isLeft) floatArrayOf(1f, 1f, 0f, 0f) else floatArrayOf(0f, 0f, 1f, 1f)
        mixer.putChannelMixingMatrix(ChannelMixingMatrix(2, 2, coeffs))
        mixer.putChannelMixingMatrix(ChannelMixingMatrix.create(1, 2))
    }

    private fun buildPlayer(): ExoPlayer {
        applyMixer()
        val rf = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf<AudioProcessor>(mixer))
                .build()
        }
        return ExoPlayer.Builder(this, rf).build()
    }

    private fun relayout() {
        val w = root.width.toFloat(); val h = root.height.toFloat()
        if (w == 0f || h == 0f || vw == 0f || vh == 0f) return
        val gap = gapDp * resources.displayMetrics.density
        val combW = 2 * w + gap
        var dw = h * vw / vh
        var dh = h
        if (dw > combW) { dw = combW; dh = combW * vh / vw }
        val x0 = (combW - dw) / 2
        tv.layoutParams = FrameLayout.LayoutParams(dw.toInt(), dh.toInt(), Gravity.TOP or Gravity.LEFT)
        tv.translationX = if (isLeft) x0 else x0 - w - gap
        tv.translationY = (h - dh) / 2
    }

    private fun startPlayback(idx: Int, pos: Long) {
        val t = now() + 1500
        send("PLAY|$idx|$pos|$t")
        playAt(idx, pos, t)
    }

    private fun playAt(idx: Int, pos: Long, localStart: Long) {
        val p = player ?: return
        curIdx = idx
        if (loadedIdx != idx) {
            val uri: Uri = if (isHost) hostUris[idx]
            else Uri.fromFile(clientFiles[idx] ?: return)
            p.setMediaItem(MediaItem.fromUri(uri))
            p.prepare()
            loadedIdx = idx
        }
        p.pause(); p.seekTo(pos); p.setPlaybackSpeed(1f)
        startRunnable?.let { ui.removeCallbacks(it) }
        val r = Runnable { p.play() }
        startRunnable = r
        ui.postDelayed(r, maxOf(0L, localStart - now()))
    }

    private fun pauseAt(pos: Long) {
        startRunnable?.let { ui.removeCallbacks(it) }
        player?.let { it.pause(); it.seekTo(pos) }
    }

    private fun onPlayPause() {
        val p = player ?: return
        if (p.isPlaying) { p.pause(); send("PAUSE|${p.currentPosition}") }
        else if (p.mediaItemCount == 0) startPlayback(0, 0)
        else startPlayback(curIdx, p.currentPosition)
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacksAndMessages(null)
        conn.stopAllEndpoints(); conn.stopAdvertising(); conn.stopDiscovery()
        player?.release(); player = null
    }
}