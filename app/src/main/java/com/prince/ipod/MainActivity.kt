package com.prince.ipod

import android.Manifest
import android.content.ComponentName
import android.content.ContentUris
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore.Audio.Media
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlin.concurrent.thread
import kotlin.math.exp
import kotlin.random.Random

class MainActivity : ComponentActivity() {
    data class Song(val id: Long, val title: String, val artist: String, val album: String, val genre: String, val track: Int)

    private lateinit var v: IpodView
    private lateinit var future: ListenableFuture<MediaController>
    private var player: MediaController? = null
    private val stack = ArrayList<Page>()
    private var songs = listOf<Song>()
    private var modeUntil = 0L
    private val prefs by lazy { getSharedPreferences("ipod", MODE_PRIVATE) }
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val ui = Handler(Looper.getMainLooper())
    private val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.light(0, 0), SystemBarStyle.light(0, 0))
        v = IpodView(this)
        setContentView(v)
        v.onTick = ::tick
        v.onButton = ::button
        show(mainMenu())

        val ask = mutableListOf(perm)
        if (Build.VERSION.SDK_INT >= 33) ask += Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) requestPermissions(ask.toTypedArray(), 1)

        future = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        future.addListener({
            val p = future.get()
            player = p; v.player = p
            p.addListener(object : Player.Listener {
                override fun onMediaMetadataChanged(md: MediaMetadata) {
                    v.art = md.artworkData?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                }
                override fun onEvents(player: Player, events: Player.Events) = v.invalidate()
            })
            v.art = p.mediaMetadata.artworkData?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            v.invalidate()
        }, mainExecutor)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        loadLibrary()
    }

    private val refresh = object : Runnable {
        override fun run() {
            if (SystemClock.uptimeMillis() > modeUntil) v.mode = 0
            v.battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) ?: 100
            v.invalidate()
            ui.postDelayed(this, 500)
        }
    }

    override fun onResume() { super.onResume(); loadLibrary(); ui.post(refresh) } // re-scan so new downloads show up
    override fun onPause() { super.onPause(); ui.removeCallbacks(refresh) }
    override fun onDestroy() { MediaController.releaseFuture(future); clicker.release(); super.onDestroy() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (stack.size > 1) button(Btn.MENU) else super.onBackPressed() }

    // ---------- library ----------

    private fun loadLibrary() {
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) return
        thread {
            val genreCol = if (Build.VERSION.SDK_INT >= 30) Media.GENRE else Media.TITLE // genre column only exists on Android 11+
            val cols = arrayOf(Media._ID, Media.TITLE, Media.ARTIST, Media.ALBUM, genreCol, Media.TRACK)
            val list = contentResolver.query(Media.EXTERNAL_CONTENT_URI, cols, "${Media.IS_MUSIC} != 0", null, null)?.use { c ->
                fun s(i: Int, def: String) = c.getString(i)?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: def
                buildList {
                    while (c.moveToNext()) add(Song(c.getLong(0), s(1, "Unknown"), s(2, "Unknown Artist"), s(3, "Unknown Album"),
                        if (Build.VERSION.SDK_INT >= 30) s(4, "Unknown Genre") else "Unknown Genre", c.getInt(5)))
                }
            } ?: emptyList()
            runOnUiThread { songs = list; v.invalidate() }
        }
    }

    private fun item(s: Song): MediaItem {
        val uri = ContentUris.withAppendedId(Media.EXTERNAL_CONTENT_URI, s.id)
        return MediaItem.Builder().setMediaId(s.id.toString()).setUri(uri)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(s.title).setArtist(s.artist).setAlbumTitle(s.album).build())
            .build()
    }

    private fun play(list: List<Song>, start: Int, shuffle: Boolean = false) {
        val p = player ?: return
        p.shuffleModeEnabled = shuffle || prefs.getBoolean("shuffle", false)
        p.setMediaItems(list.map(::item), start, 0)
        p.prepare(); p.play()
        show(Page("Now Playing", null))
    }

    // ---------- menus ----------

    private fun show(pg: Page) { stack += pg; v.page = pg; v.invalidate() }

    private fun mainMenu() = Page("iPod", listOf(
        Row("Music", true) { show(musicMenu()) },
        Row("Shuffle Songs") { if (songs.isNotEmpty()) play(songs, Random.nextInt(songs.size), shuffle = true) },
        Row("Settings", true) { show(settingsMenu()) },
        Row("Now Playing", true) { show(Page("Now Playing", null)) },
    ))

    private fun musicMenu() = Page("Music", listOf(
        Row("Artists", true) { show(groups("Artists") { it.artist }) },
        Row("Albums", true) { show(groups("Albums") { it.album }) },
        Row("Songs", true) { show(songList("Songs", songs.sortedBy { it.title.lowercase() })) },
        Row("Genres", true) { show(groups("Genres") { it.genre }) },
    ))

    private fun groups(title: String, key: (Song) -> String): Page {
        val g = songs.groupBy(key).toSortedMap(String.CASE_INSENSITIVE_ORDER)
        if (g.isEmpty()) return songList(title, emptyList())
        return Page(title, g.map { (name, list) ->
            Row(name, true) { show(songList(name, list.sortedWith(compareBy({ it.album.lowercase() }, { it.track }, { it.title.lowercase() })))) }
        })
    }

    private fun songList(title: String, list: List<Song>) = Page(title,
        if (list.isEmpty()) listOf(Row(if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) "No Music" else "Allow music access in Settings"))
        else list.mapIndexed { i, s -> Row(s.title) { play(list, i) } })

    private fun settingsMenu(): Page {
        val repeatNames = mapOf(Player.REPEAT_MODE_OFF to "Off", Player.REPEAT_MODE_ONE to "One", Player.REPEAT_MODE_ALL to "All")
        return Page("Settings", listOf(
            Row("Shuffle", right = { if (prefs.getBoolean("shuffle", false)) "Songs" else "Off" }) {
                val on = !prefs.getBoolean("shuffle", false)
                prefs.edit().putBoolean("shuffle", on).apply(); player?.shuffleModeEnabled = on
            },
            Row("Repeat", right = { repeatNames[player?.repeatMode ?: 0] }) {
                player?.run { repeatMode = (repeatMode + 1) % 3 }
            },
            Row("Clicker", right = { if (prefs.getBoolean("clicker", true)) "On" else "Off" }) {
                prefs.edit().putBoolean("clicker", !prefs.getBoolean("clicker", true)).apply()
            },
            Row("About", true) {
                show(Page("About", listOf(
                    Row("Songs", right = { songs.size.toString() }),
                    Row("Artists", right = { songs.distinctBy { it.artist }.size.toString() }),
                    Row("Albums", right = { songs.distinctBy { it.album }.size.toString() }),
                    Row("Version", right = { "1.0" }),
                )))
            },
        ))
    }

    // ---------- wheel ----------

    private fun tick(d: Int) {
        val pg = stack.last()
        val rows = pg.rows
        if (rows != null) {
            val s = (pg.sel + d).coerceIn(0, rows.size - 1)
            if (s == pg.sel) return
            pg.sel = s
        } else {
            val p = player ?: return
            if (v.mode == 2) p.seekTo((p.currentPosition + d * 5000L).coerceIn(0, p.duration.coerceAtLeast(0)))
            else { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (d > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0); v.mode = 1 }
            modeUntil = SystemClock.uptimeMillis() + 2500
        }
        click(); v.invalidate()
    }

    private fun button(b: Btn) {
        click()
        val p = player
        val pg = stack.last()
        when (b) {
            Btn.MENU -> if (stack.size > 1) { stack.removeAt(stack.size - 1); v.page = stack.last(); v.mode = 0 }
            Btn.PLAY -> p?.run {
                if (isPlaying) pause() else {
                    if (playbackState == Player.STATE_IDLE) prepare()
                    if (playbackState == Player.STATE_ENDED) seekToDefaultPosition(0)
                    play()
                }
            }
            Btn.NEXT -> p?.seekToNext()
            Btn.PREV -> p?.seekToPrevious() // restarts the song if past 3s, like the iPod
            Btn.SELECT -> pg.rows?.getOrNull(pg.sel)?.action?.invoke() ?: run {
                v.mode = if (v.mode == 2) 0 else 2 // center button on Now Playing toggles scrubbing
                modeUntil = SystemClock.uptimeMillis() + 3000
            }
        }
        v.invalidate()
    }

    // The iPod clicker: a 4ms decaying noise burst, synthesized so no sound file is needed.
    private val clicker: AudioTrack by lazy {
        val n = 44100 * 4 / 1000
        val pcm = ShortArray(n) { i -> ((Random.nextFloat() * 2 - 1) * 9000 * exp(-i / (n / 4f))).toInt().toShort() }
        AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(44100).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(n * 2).build()
            .also { it.write(pcm, 0, n) }
    }

    private fun click() {
        if (!prefs.getBoolean("clicker", true)) return
        clicker.run { stop(); reloadStaticData(); play() }
    }
}
