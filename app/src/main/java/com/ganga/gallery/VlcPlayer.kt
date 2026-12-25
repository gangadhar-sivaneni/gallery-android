package com.ganga.gallery

import android.content.Context
import android.graphics.PixelFormat
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import kotlin.concurrent.thread

/**
 * True when ExoPlayer would play the video black or silent: the phone has no decoder for its picture or sound, or
 * ExoPlayer left the track out because it doesn't know the format (ProRes in .mov, MP2 sound in .avi).
 * A missing sound track is normal in MP4/MOV (screen recordings, slow motion), so there it is taken at its word.
 */
@OptIn(UnstableApi::class)
fun needsVlc(t: Tracks, mime: String): Boolean {
    fun bad(type: Int) = t.containsType(type) && !t.isTypeSupported(type, /* allowExceedsCapabilities= */ true)
    return bad(C.TRACK_TYPE_VIDEO) || bad(C.TRACK_TYPE_AUDIO) || !t.containsType(C.TRACK_TYPE_VIDEO) ||
        (!t.containsType(C.TRACK_TYPE_AUDIO) && mime !in setOf("video/mp4", "video/quicktime", "video/3gpp", "video/3gpp2"))
}

/** True when Android fell back to its slow software decoder for a video larger than Full HD. */
fun slowDecoder(name: String, width: Int, height: Int) =
    (name.startsWith("c2.android.") || name.startsWith("OMX.google.")) && width * height > 1920 * 1088

/**
 * Plays what the phone's own decoders can't (AC3/DTS sound, MPEG-2, DivX, WMV, FLV…) with VLC's built-in ones.
 * It is a normal media3 [Player], so the viewer's controls, gestures and picture-in-picture work unchanged.
 * ponytail: doesn't pause when headphones are unplugged (ExoPlayer does); add a BECOMING_NOISY receiver if missed.
 */
@OptIn(UnstableApi::class)
class VlcPlayer(private val ctx: Context, private val item: MediaItem, startMs: Long, autoplay: Boolean, tooBig: Boolean = false) : SimpleBasePlayer(Looper.getMainLooper()) {
    private val mp = MediaPlayer(engine(ctx))
    private val file = runCatching { ctx.contentResolver.openFileDescriptor(item.localConfiguration!!.uri, "r") }.getOrNull()
    private var status = if (file == null) STATE_IDLE else STATE_BUFFERING
    private var error = if (file == null) failure() else null
    private var wantPlay = autoplay
    private var started = false
    private var repeat = REPEAT_MODE_OFF
    private var speed = 1f
    private var vol = 1f
    private var length = C.TIME_UNSET
    private var size = VideoSize.UNKNOWN
    private var sideways = false
    private var hasSubs = false
    private var selection = TrackSelectionParameters.DEFAULT
    private var sawPicture = false
    private var firstFrame = false
    private var pendingSeek = C.TIME_UNSET
    // VLC reports the time a few times a second; in between it is estimated so the seek line moves smoothly
    private var time = startMs
    private var timeAt = 0L

    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setOnAudioFocusChangeListener { if (it < 0 && it != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK && !mp.isReleased) pause() }.build()

    private var view: SurfaceView? = null
    // The phone's decoder draws straight to the screen (copying each frame made big videos lag), so VLC can't paint
    // subtitles into the picture: they get this see-through layer on top of it
    private var subs: SurfaceView? = null
    private val resized = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> fit(v) }

    /** PlayerView gives the surface the shape to show (fit, crop, stretch, 16:9…), so VLC just fills it. */
    private fun fit(v: View) {
        if (v.width <= 0 || v.height <= 0) return
        mp.vlcVout.setWindowSize(v.width, v.height)
        // VLC applies this before it turns a sideways video upright, hence the swap
        if (size != VideoSize.UNKNOWN) mp.aspectRatio = if (sideways) "${v.height}:${v.width}" else "${v.width}:${v.height}"
    }

    private fun readSize() {
        val t = mp.currentVideoTrack ?: return
        if (t.width <= 0 || t.height <= 0) return
        val sar = if (t.sarNum > 0 && t.sarDen > 0) t.sarNum.toFloat() / t.sarDen else 1f
        sideways = t.orientation >= 4 // LeftTop and later: filmed sideways
        size = if (sideways) VideoSize(t.height, t.width, 1 / sar) else VideoSize(t.width, t.height, sar)
        // PlayerView reshapes the surface for this size first (that calls fit by itself when the shape changes)
        view?.let { it.postDelayed({ if (it === view) fit(it) }, 100) }
    }

    private fun attach(v: SurfaceView) = mp.vlcVout.run {
        if (areViewsAttached()) detachViews()
        setVideoView(v)
        subs?.let { setSubtitlesView(it) }
        attachViews()
        fit(v)
    }

    /** Leaving the app destroys the surface and VLC lets go of it; hook up the new one and redraw the frame. */
    private val surface = object : SurfaceHolder.Callback {
        override fun surfaceCreated(h: SurfaceHolder) {
            val v = view ?: return
            if (!started || mp.vlcVout.areViewsAttached()) return
            redraw = true
            attach(v)
            mp.setVideoTrackEnabled(true)
        }
        override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {}
        override fun surfaceDestroyed(h: SurfaceHolder) {}
    }

    /**
     * Back from Home while paused: the new surface is empty, and VLC draws nothing on it until its decoder starts afresh,
     * so reselect the picture and jump to the same spot. While playing the next frame comes by itself.
     */
    private var redraw = false
    private fun redrawPaused() {
        redraw = false
        val t = mp.videoTrack
        if (wantPlay || status != STATE_READY || t < 0) return
        mp.videoTrack = -1; mp.videoTrack = t
        mp.time = position()
    }

    init {
        if (file != null) {
            org.videolan.libvlc.Media(engine(ctx), file.fileDescriptor).apply {
                setHWDecoderEnabled(!tooBig, false)
                // no edge smoothing: hardly visible at this size, and it lets the processor keep up
                if (tooBig) addOption(":avcodec-skiploopfilter=4")
                addOption(":sub-track=0") // show the first subtitle track inside the file
                if (startMs > 0) addOption(":start-time=${startMs / 1000f}")
                if (!autoplay) addOption(":start-paused")
                mp.media = this
                release()
            }
            mp.setEventListener(::onEvent)
        }
    }

    private fun failure() = PlaybackException("VLC can't play this file", null, PlaybackException.ERROR_CODE_DECODING_FAILED)

    private fun onEvent(e: MediaPlayer.Event) {
        if (mp.isReleased) return
        when (e.type) {
            MediaPlayer.Event.Playing -> {
                status = STATE_READY; mp.rate = speed; mp.volume = (vol * 100).toInt()
                if (pendingSeek != C.TIME_UNSET) { mp.time = pendingSeek; pendingSeek = C.TIME_UNSET }
                tick(time)
                if (!wantPlay) mp.pause() // paused while it was still opening
            }
            MediaPlayer.Event.Paused -> { status = STATE_READY; tick(position()) }
            MediaPlayer.Event.TimeChanged -> { tick(e.timeChanged); return } // read through the position supplier
            MediaPlayer.Event.LengthChanged -> if (e.lengthChanged > 0) length = e.lengthChanged
            MediaPlayer.Event.Vout -> if (e.voutCount > 0) { sawPicture = true; firstFrame = true; readSize(); if (redraw) redrawPaused() }
            MediaPlayer.Event.ESAdded -> if (e.esChangedType == IMedia.Track.Type.Text) hasSubs = true else return
            MediaPlayer.Event.EndReached -> when {
                !sawPicture && length <= 0 -> { status = STATE_IDLE; error = failure() } // nothing in it could be read
                repeat != REPEAT_MODE_OFF -> restart(0)
                else -> { status = STATE_ENDED; if (length > 0) tick(length) }
            }
            MediaPlayer.Event.EncounteredError -> { status = STATE_IDLE; error = failure() }
            else -> return
        }
        invalidateState()
        firstFrame = false
    }

    private fun tick(ms: Long) { time = ms; timeAt = SystemClock.elapsedRealtime() }
    private fun position(): Long {
        val run = if (status == STATE_READY && wantPlay) ((SystemClock.elapsedRealtime() - timeAt).coerceAtMost(500) * speed).toLong() else 0
        return (time + run).coerceAtLeast(0).let { if (length > 0) it.coerceAtMost(length) else it }
    }

    /** VLC can't seek once it reached the end: stop, play again, then jump. */
    private fun restart(ms: Long) {
        status = STATE_BUFFERING; pendingSeek = ms; tick(ms)
        mp.stop()
        file?.let { runCatching { Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_SET) } } // VLC reads on from wherever the file was left
        mp.play()
    }

    override fun getState(): State {
        // a selected video track: PlayerView keeps its black cover on without one
        val groups = buildList {
            add(track("video", MimeTypes.VIDEO_UNKNOWN))
            if (hasSubs) add(track("text", MimeTypes.TEXT_UNKNOWN))
        }
        return State.Builder()
            .setAvailableCommands(COMMANDS)
            .setPlayWhenReady(wantPlay, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(status).setPlayerError(error)
            .setRepeatMode(repeat).setVolume(vol).setPlaybackParameters(PlaybackParameters(speed))
            .setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000)
            .setTrackSelectionParameters(selection)
            .setVideoSize(size).setNewlyRenderedFirstFrame(firstFrame)
            .setPlaylist(
                listOf(
                    MediaItemData.Builder("video").setMediaItem(item).setTracks(Tracks(groups)).setIsSeekable(true)
                        .setDurationUs(if (length > 0) length * 1000 else C.TIME_UNSET).build(),
                ),
            )
            .setContentPositionMs(PositionSupplier(::position))
            .build()
    }

    private fun track(id: String, mime: String) =
        Tracks.Group(TrackGroup(id, Format.Builder().setId(id).setSampleMimeType(mime).build()), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true))

    private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handlePrepare() = done()
    override fun handleStop(): ListenableFuture<*> { mp.stop(); status = STATE_IDLE; return done() }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        tick(position())
        wantPlay = playWhenReady
        if (playWhenReady) audio.requestAudioFocus(focus)
        if (started) if (playWhenReady) mp.play() else mp.pause()
        return done()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val ms = if (positionMs == C.TIME_UNSET) 0 else positionMs
        when (status) {
            STATE_ENDED -> restart(ms)
            STATE_READY -> { mp.time = ms; tick(ms) }
            else -> { pendingSeek = ms; tick(ms) }
        }
        return done()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        tick(position()); speed = playbackParameters.speed; mp.rate = speed
        return done()
    }

    override fun handleSetVolume(volume: Float): ListenableFuture<*> { vol = volume; mp.volume = (volume * 100).toInt(); return done() }
    override fun handleSetVolume(volume: Float, volumeOperationType: Int) = handleSetVolume(volume)
    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> { repeat = repeatMode; return done() }

    override fun handleSetTrackSelectionParameters(trackSelectionParameters: TrackSelectionParameters): ListenableFuture<*> {
        selection = trackSelectionParameters
        if (C.TRACK_TYPE_TEXT in selection.disabledTrackTypes) mp.spuTrack = -1
        else if (started && mp.spuTrack < 0) mp.spuTracks?.firstOrNull { it.id >= 0 }?.let { mp.spuTrack = it.id }
        return done()
    }

    override fun handleSetVideoOutput(videoOutput: Any): ListenableFuture<*> {
        val v = videoOutput as? SurfaceView ?: return done()
        detach()
        view = v
        v.addOnLayoutChangeListener(resized)
        (v.parent as? ViewGroup)?.let { p ->
            subs = SurfaceView(v.context).apply { setZOrderMediaOverlay(true); holder.setFormat(PixelFormat.TRANSLUCENT) }.also { p.addView(it, p.indexOfChild(v) + 1, ViewGroup.LayoutParams(-1, -1)) }
        }
        attach(v)
        v.holder.addCallback(surface)
        // VLC drops the picture if it starts without a surface, so playback begins here
        if (!started && file != null) {
            started = true
            if (wantPlay) audio.requestAudioFocus(focus)
            mp.play()
            item.localConfiguration?.subtitleConfigurations?.forEach { mp.addSlave(IMedia.Slave.Type.Subtitle, it.uri, true) }
        }
        return done()
    }

    override fun handleClearVideoOutput(videoOutput: Any?): ListenableFuture<*> { detach(); return done() }

    private fun detach() {
        view?.let { it.removeOnLayoutChangeListener(resized); it.holder.removeCallback(surface) }
        view = null
        if (mp.vlcVout.areViewsAttached()) mp.vlcVout.detachViews()
        subs?.let { (it.parent as? ViewGroup)?.removeView(it) }
        subs = null
    }

    override fun handleRelease(): ListenableFuture<*> {
        mp.setEventListener(null)
        audio.abandonAudioFocusRequest(focus)
        detach()
        thread { mp.stop(); mp.release(); file?.close() } // stopping waits for VLC's threads: not on the UI thread
        return done()
    }

    companion object {
        private var vlc: LibVLC? = null
        /** One engine for the app, loaded the first time a video needs it. */
        private fun engine(ctx: Context) = vlc ?: LibVLC(ctx.applicationContext).also { vlc = it }

        private val COMMANDS = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SET_SPEED_AND_PITCH, Player.COMMAND_SET_REPEAT_MODE, Player.COMMAND_GET_VOLUME, Player.COMMAND_SET_VOLUME,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA,
            Player.COMMAND_GET_TRACKS, Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS, Player.COMMAND_SET_VIDEO_SURFACE,
        ).build()
    }
}
