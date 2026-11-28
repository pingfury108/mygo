package dev.mygo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.MediaMetadataRetriever
import android.media.PlaybackParams
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import java.io.File
import java.io.FileOutputStream
import org.json.JSONObject

private class PlayerView(context: Context, val id: Long, args: JSONObject) : TextureView(context), TextureView.SurfaceTextureListener {
    val player = MediaPlayer()
    var ready = false
    var ended = false
    var error = ""
    var panscan = args.optDouble("panscan", 0.0).toFloat().coerceIn(0f, 1f)
    private val auto = args.optBoolean("autoPlay")
    private var buffering = false
    private var volume = if (args.optBoolean("muted")) 0f else 1f
    private var ducked = false
    private var resumeOnFocus = false

    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focus: AudioFocusRequest? = null

    private val onFocus = AudioManager.OnAudioFocusChangeListener { change ->
        main.post {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    resumeOnFocus = false
                    pauseForFocus()
                    abandonFocus()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    resumeOnFocus = runCatching { ready && player.isPlaying }.getOrDefault(false)
                    pauseForFocus()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    ducked = true
                    applyVolume()
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    val wasDucked = ducked
                    ducked = false
                    if (wasDucked) applyVolume()
                    if (resumeOnFocus) {
                        resumeOnFocus = false
                        if (ready) runCatching { player.start() }
                        send()
                    }
                }
            }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (runCatching { ready && player.isPlaying }.getOrDefault(false)) send()
            main.postDelayed(this, 250)
        }
    }

    init {
        surfaceTextureListener = this
        player.isLooping = args.optBoolean("loop")
        runCatching {
            player.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build())
        }
        applyVolume()
        val source = args.optString("source")
        try {
            if (source.contains("://")) player.setDataSource(context, Uri.parse(source)) else player.setDataSource(source)
        } catch (e: Exception) {
            error = e.toString()
        }
        player.setOnPreparedListener {
            ready = true
            buffering = false
            if (auto) {
                takeAudioFocus()
                runCatching { it.start() }
            }
            send()
        }
        player.setOnCompletionListener {
            ended = true
            buffering = false
            abandonFocus()
            send()
        }
        player.setOnVideoSizeChangedListener { _, _, _ ->
            fit()
            send()
        }
        player.setOnInfoListener { _, what, _ ->
            when (what) {
                MediaPlayer.MEDIA_INFO_BUFFERING_START -> {
                    buffering = true
                    send()
                }
                MediaPlayer.MEDIA_INFO_BUFFERING_END -> {
                    buffering = false
                    send()
                }
            }
            false
        }
        player.setOnSeekCompleteListener {
            buffering = false
            send()
        }
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fit() }
        player.setOnErrorListener { _, what, extra ->
            error = "MediaPlayer error $what/$extra"
            buffering = false
            abandonFocus()
            send()
            true
        }
        main.post(tick)
    }

    /**
     * Shows the video in the view, keeping its shape. Panscan 0 fits the
     * whole video in the view; 1 fills the view and crops what is over,
     * as mpv's panscan does.
     */
    private fun fit() {
        val vw = runCatching { player.videoWidth }.getOrDefault(0).toFloat()
        val vh = runCatching { player.videoHeight }.getOrDefault(0).toFloat()
        if (vw <= 0 || vh <= 0 || width == 0 || height == 0) return
        val contain = minOf(width / vw, height / vh)
        val cover = maxOf(width / vw, height / vh)
        val k = contain + (cover - contain) * panscan
        val sx = vw * k / width
        val sy = vh * k / height
        val m = android.graphics.Matrix()
        m.setScale(sx, sy, width / 2f, height / 2f)
        setTransform(m)
    }

    fun setPanscan(value: Double) {
        panscan = value.toFloat().coerceIn(0f, 1f)
        fit()
        send()
    }

    private fun applyVolume() {
        val v = if (ducked) volume * 0.2f else volume
        runCatching { player.setVolume(v, v) }
    }

    fun setVolume(v: Float) {
        volume = v.coerceIn(0f, 1f)
        applyVolume()
    }

    private fun takeAudioFocus() {
        if (focus != null) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build())
            .setOnAudioFocusChangeListener(onFocus, main)
            .build()
        focus = req
        runCatching { audio.requestAudioFocus(req) }
    }

    private fun abandonFocus() {
        focus?.let { runCatching { audio.abandonAudioFocusRequest(it) } }
        focus = null
        resumeOnFocus = false
        if (ducked) {
            ducked = false
            applyVolume()
        }
    }

    private fun pauseForFocus() {
        runCatching { if (ready && player.isPlaying) player.pause() }
        send()
    }

    fun play() {
        ended = false
        if (!ready) return
        takeAudioFocus()
        runCatching { player.start() }
        send()
    }

    fun pause() {
        if (ready) runCatching { player.pause() }
        abandonFocus()
        send()
    }

    fun seek(ms: Long) {
        ended = false
        if (!ready) return
        runCatching { player.seekTo(ms, MediaPlayer.SEEK_CLOSEST) }
    }

    // Setting PlaybackParams starts a paused player on some devices, so the
    // state is put back: a speed chosen while paused stays paused.
    fun setRate(rate: Float) {
        if (!ready || rate <= 0f) return
        runCatching {
            val playing = player.isPlaying
            player.playbackParams = PlaybackParams().setSpeed(rate)
            if (!playing) player.pause()
        }
        send()
    }

    fun send() {
        // MediaPlayer throws from these once it is in the Error state, and the
        // report itself must still reach the app so it can show the failure.
        val playing = runCatching { ready && player.isPlaying }.getOrDefault(false)
        val position = runCatching { if (ready) player.currentPosition else 0 }.getOrDefault(0)
        val duration = runCatching { if (ready) player.duration else 0 }.getOrDefault(0)
        val w = runCatching { player.videoWidth }.getOrDefault(0)
        val h = runCatching { player.videoHeight }.getOrDefault(0)
        PluginHost.emit("videoplayer", "state", JSONObject().put("id", id).put("ready", ready).put("ended", ended)
            .put("playing", playing).put("buffering", buffering)
            .put("positionMs", position).put("durationMs", duration)
            .put("width", w).put("height", h).put("error", error))
    }

    fun dispose() {
        main.removeCallbacks(tick)
        abandonFocus()
        player.release()
    }

    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
        player.setSurface(Surface(t))
        if (error.isEmpty() && !ready) runCatching { player.prepareAsync() }.onFailure { error = it.toString(); send() }
    }

    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture) = true
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
}

class VideoPlayerPlugin : MyGoPlugin {
    private val views = HashMap<Long, PlayerView>()

    init {
        PluginHost.registerView("videoplayer") { context, id, args ->
            PlayerView(context, id, args).also { views[id] = it }
        }
    }

    override fun call(method: String, args: JSONObject, reply: PluginReply) {
        if (method == "thumbnail") {
            thumbnail(args, reply)
            return
        }
        val v = views[args.optLong("id")]
        if (v == null) {
            reply.failure(PluginFailure("NoView"))
            return
        }
        when (method) {
            "play" -> v.play()
            "pause" -> v.pause()
            "seek" -> v.seek(args.optLong("ms"))
            "volume" -> v.setVolume(args.optDouble("volume", 1.0).toFloat())
            "rate" -> v.setRate(args.optDouble("rate", 1.0).toFloat())
            "panscan" -> v.setPanscan(args.optDouble("value", 0.0))
            "dispose" -> {
                v.dispose()
                views.remove(args.optLong("id"))
            }
            else -> {
                reply.failure(PluginFailure("NoMethod", method))
                return
            }
        }
        reply.success(null)
    }

    // thumbnail writes a frame with the system's reader, for a build with no
    // ffmpeg. It runs off the UI thread: a WebDAV frame waits on the network.
    private fun thumbnail(args: JSONObject, reply: PluginReply) {
        val source = args.optString("source")
        val path = args.optString("path")
        val at = args.optLong("ms", 0L)
        val width = args.optInt("width", 640).coerceIn(64, 1920)
        val headers = args.optJSONObject("headers")
        Thread {
            try {
                val mmr = MediaMetadataRetriever()
                try {
                    val h = HashMap<String, String>()
                    if (headers != null) {
                        for (k in headers.keys()) h[k] = headers.optString(k)
                    }
                    if (source.contains("://")) mmr.setDataSource(source, h) else mmr.setDataSource(source)
                    val frame = mmr.getFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: throw IllegalStateException("no frame")
                    val height = maxOf(1, (frame.height.toLong() * width / frame.width).toInt())
                    val scaled = Bitmap.createScaledBitmap(frame, width, height, true)
                    File(path).parentFile?.mkdirs()
                    FileOutputStream(path).use { scaled.compress(Bitmap.CompressFormat.JPEG, 84, it) }
                    if (scaled !== frame) scaled.recycle()
                    frame.recycle()
                } finally {
                    mmr.release()
                }
                Handler(Looper.getMainLooper()).post { reply.success(JSONObject().put("path", path)) }
            } catch (e: Exception) {
                Handler(Looper.getMainLooper()).post { reply.failure(PluginFailure("Thumbnail", e.toString())) }
            }
        }.start()
    }
}
