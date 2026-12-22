package com.joechen.musicplayer

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.content.pm.PackageManager
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Rect
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.UpdateAppearance
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.View
import android.view.ViewGroup
import android.util.TypedValue
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.TextViewCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val SHUFFLE_CHUNK = 500
    }

    private val bg = Color.parseColor("#101216")
    private val card = Color.parseColor("#1E2430")
    private val accent = Color.parseColor("#4FC3F7")
    private val karaGreen = Color.parseColor("#4ADE80")
    private val sub = Color.parseColor("#9AA4B2")

    private lateinit var db: Db
    private var songs: List<Song> = emptyList()
    private var songById: Map<Long, Song> = emptyMap()
    private var currentPath = ""
    private var searchQuery = ""

    private lateinit var root: FrameLayout
    private lateinit var browseScreen: LinearLayout
    private lateinit var playerScreen: LinearLayout
    private lateinit var headerText: TextView
    private lateinit var pathText: TextView
    private lateinit var searchBox: EditText
    private lateinit var listView: RecyclerView
    private lateinit var adapter: RowAdapter
    private lateinit var shuffleAllBtn: Button
    private lateinit var reshuffleBtn: Button
    private lateinit var shuffleRow: LinearLayout
    private lateinit var colorCircleBtn: Button
    /** User-chosen karaoke current-line / effect color. */
    private var karaColor: Int = Color.parseColor("#4ADE80")
    private lateinit var miniBar: LinearLayout
    private lateinit var miniTitle: TextView
    private lateinit var miniPlayBtn: Button
    private lateinit var miniNextBtn: Button

    private lateinit var npFolder: TextView
    private lateinit var npTitle: TextView
    private lateinit var npArtist: TextView
    private lateinit var npCover: ImageView
    private lateinit var npCoverPlaceholder: TextView
    private lateinit var cacheSizeText: TextView
    private var coverSongId: Long = -1
    private lateinit var npLyric: TextView
    private lateinit var npSeek: SeekBar
    private lateinit var npTime: TextView
    private lateinit var npPlayBtn: Button
    private lateinit var npShuffleBtn: Button
    private lateinit var karaFontBtn: Button
    /** v16: karaoke lyric font choice (preset key or "custom"). */
    private var fontKey = "default"
    private var customFontName = ""
    private var karaTypeface: Typeface? = null

    // karaoke mode overlay (tap lyric on now-playing to enter)
    private lateinit var karaokeScreen: FrameLayout
    private lateinit var karaPrev: TextView
    private lateinit var karaCurrent: TextView
    private lateinit var karaNext: TextView
    private lateinit var karaPaused: TextView
    private lateinit var karaSkip: TextView
    // long-press left/right half (>2 s, ring fills) = prev/next;
    // short tap = pause/resume immediately, no delay
    private lateinit var karaHoldRing: KaraokeHoldRingView
    private var karaDownMs = 0L
    private var karaDownX = 0f
    private var karaHoldTriggered = false
    private var karaHoldActive = false
    private lateinit var karaColumn: LinearLayout
    private lateinit var karaScrubList: LinearLayout
    private lateinit var karaScrubRows: List<TextView>
    private lateinit var karaScrubTime: TextView
    private var karaDisplayedIndex = Int.MIN_VALUE
    private var karaCurrentIndex = -1
    private lateinit var karaEffectView: KaraokeEffectView
    private lateinit var karaEffectBtn: Button
    private lateinit var karaExitBtn: Button
    private lateinit var karaLyricsBtn: Button
    /** v21: MediaStore ids whose lyrics the user turned off
     *  (wrong lyrics matched); karaoke shows the title screen. */
    private val lyricsOffIds = HashSet<Long>()
    private var effectTemplate = FxTemplate.GLOW
    // v27 starlight motion-graphics text entrance
    private var starAnimator: ValueAnimator? = null
    private var dashAnimator: ValueAnimator? = null
    // v39 dash: second text layer carrying the previous line
    // through its extended +1.5 s fly-out while the new line
    // already flies in on karaCurrent
    private lateinit var karaDashGhost: TextView
    private var dashGhostAnimator: ValueAnimator? = null
    private var dashCruiseVel = 0.16f // v42 scale/sec floor
    // v43: dash lyric text is half size (22sp vs 44sp).
    // v46: dash title screen uses the full 44sp like other
    // templates (half size scaled x2-2.5 broke wrapping and
    // line spacing); only flying lyric lines stay 22sp.
    private fun karaCurrentTextSize() =
        if (effectTemplate == FxTemplate.DASH && !dashTitleMode) 22f else 44f
    // v44: dash no-lyrics / lyrics-off shows the same three
    // lines as other templates (folder / title / artist),
    // breathing 1.0 -> 1.2 -> 1.0 (v46), instead of the
    // single flying title. True while that title screen is
    // up in dash; cleared when real lyric lines take over.
    private var dashTitleMode = false
    private var starTitleCounter = 0
    private var activityResumed = false
    private var karaScrubbing = false
    private var karaTouchDownY = 0f
    private var karaScrubStartIndex = 0
    private var karaScrubFocusIndex = 0

    // "全部歌曲隨機播放": full shuffled order kept as lightweight Song refs;
    // MediaItems are fed to the player in chunks so tens of thousands of
    // songs never have to be parcelled to the session in one go.
    private var shuffleAllOrder: List<Song> = emptyList()
    private var shuffleAllNext = 0
    /** Order index of controller item 0 (non-zero after a resume
     *  restore, which feeds a chunk starting before the saved song). */
    private var shuffleAllBaseIndex = 0

    // v18: resume-after-close. Queue/source song IDs live in binary
    // files (tens of thousands of IDs are too big for SharedPreferences
    // XML to rewrite every few seconds); small metadata in prefs.
    private data class SavedPlayback(
        val kind: QueueKind, val currentId: Long, val orderIndex: Int,
        val positionMs: Long, val durationMs: Long, val title: String,
        val artist: String, val folder: String, val folderShuffle: Boolean
    )
    private var lastQueueSignature = 0L
    private var progressTickCount = 0
    private var pendingRestore = false
    private var pendingRestoreKaraoke = true
    private var pendingRestoreAutoplay = false
    private var startupOpenKaraoke = false

    // Queue management (v11): both shuffle modes use our own shuffled
    // order (player shuffleMode stays OFF) so "last song of the round"
    // is well-defined and the next round can auto-start reshuffled.
    private enum class QueueKind { NONE, FOLDER, SHUFFLE_ALL }
    private var queueKind = QueueKind.NONE
    /** Source list of the current folder/search queue. */
    private var folderQueueSongs: List<Song> = emptyList()
    /** 資料夾隨機 ON / 資料夾順播 OFF, persisted. */
    private var folderShuffle = false

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var lyricLines: List<LyricLine> = emptyList()
    private var lyricLastMs: Long = 0
    private var lyricSongId: Long = -1
    private val io = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var seeking = false

    private sealed class Row {
        data class Folder(val name: String, val path: String, val count: Int) : Row()
        data class SongRow(val song: Song) : Row()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = Db(this)
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        effectTemplate = prefs
            .getInt("kara_effect", FxTemplate.GLOW)
            .coerceIn(FxTemplate.GLOW, FxTemplate.DASH) // v12: OFF removed; v38: dash
        karaColor = prefs.getInt("kara_color", Color.parseColor("#4ADE80"))
        folderShuffle = prefs.getBoolean("folder_shuffle", false)
        prefs.getStringSet("lyrics_off_ids", emptySet())
            ?.forEach { it.toLongOrNull()?.let { id -> lyricsOffIds.add(id) } }
        fontKey = prefs.getString("kara_font_key", "default") ?: "default"
        customFontName = prefs.getString("kara_font_name", "") ?: ""
        karaTypeface = resolveTypeface(fontKey)
        // notification / headset "next" on the last song of a shuffle
        // round: service intercepts and asks us to start the next round
        QueueBus.onNextAtEnd = {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                isAtRoundEnd() && startNextRound()
            } else {
                var handled = false
                val latch = java.util.concurrent.CountDownLatch(1)
                handler.post {
                    handled = isAtRoundEnd() && startNextRound()
                    latch.countDown()
                }
                latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                handled
            }
        }
        buildUi()
        // Startup: resume state exists -> open SpaceKara directly
        // (paused at saved position); never played -> FileSetting main.
        if (loadSavedPlayback() != null) {
            startupOpenKaraoke = true
            pendingRestore = true
            pendingRestoreKaraoke = true
            pendingRestoreAutoplay = false
        }
        updateModeButtons()
        connectController()
        requestPermissionsIfNeeded()
    }

    // ---------- UI construction ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun bigButton(label: String, size: Float = 20f): Button = Button(this).apply {
        text = label; textSize = size; setTextColor(Color.WHITE)
        setBackgroundColor(card)
        minWidth = dp(72); minHeight = dp(72)
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(bg) }

        // --- browse screen ---
        browseScreen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        // v23: LOGO before app title, FileSetting label after
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                .apply { rightMargin = dp(10) }
        })
        headerText = text("Space Kara DAP", 24f, Color.WHITE, true)
        headerRow.addView(headerText)
        headerRow.addView(text("  FileSetting", 15f, sub))
        browseScreen.addView(headerRow)
        pathText = text("", 15f, sub)
        browseScreen.addView(pathText)

        val searchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        searchBox = EditText(this).apply {
            hint = "搜尋歌名或歌手"
            setHintTextColor(sub); setTextColor(Color.WHITE); textSize = 17f
            setBackgroundColor(card); setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val searchBtn = bigButton("搜尋", 16f).apply {
            minHeight = dp(52)
            setOnClickListener {
                searchQuery = searchBox.text.toString().trim()
                refreshList()
            }
        }
        val clearBtn = bigButton("清除", 16f).apply {
            minHeight = dp(52)
            setOnClickListener {
                searchBox.setText(""); searchQuery = ""; refreshList()
            }
        }
        searchRow.addView(searchBox); searchRow.addView(searchBtn); searchRow.addView(clearBtn)
        browseScreen.addView(searchRow)

        // shuffle-all + reshuffle buttons + karaoke color circle
        // (root screen only). This row is near the top, so it can use
        // the full width; the camera obstruction is bottom-right.
        shuffleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10); bottomMargin = dp(4) }
        }
        shuffleAllBtn = Button(this).apply {
            text = "🔀 全部歌曲隨機播放"
            textSize = 19f
            setTextColor(Color.parseColor("#0B1520"))
            setTypeface(typeface, Typeface.BOLD)
            setBackgroundColor(accent)
            minHeight = dp(68)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            setOnClickListener { playAllShuffled() }
        }
        reshuffleBtn = Button(this).apply {
            text = "重新洗牌"
            textSize = 17f
            setTextColor(Color.WHITE)
            setBackgroundColor(card)
            minWidth = dp(96); minHeight = dp(68)
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(68))
                .apply { leftMargin = dp(10) }
            setOnClickListener { reshuffleAll() }
        }
        shuffleRow.addView(shuffleAllBtn)
        shuffleRow.addView(reshuffleBtn)
        browseScreen.addView(shuffleRow)

        listView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        adapter = RowAdapter()
        listView.adapter = adapter
        browseScreen.addView(listView)

        // mini player at TOP of main screen only: below header/search/shuffle, above folder list
        miniBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(card)
            setPadding(dp(12), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6); bottomMargin = dp(6) }
            visibility = View.GONE
            setOnClickListener {
                if (controller?.currentMediaItem == null && loadSavedPlayback() != null)
                    restoreSavedPlayback(openKaraoke = true, autoplay = false)
                else enterKaraoke()
            }
        }
        miniTitle = text("", 17f).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        miniPlayBtn = bigButton("▶", 20f).apply {
            minWidth = dp(64); minHeight = dp(64)
            setOnClickListener { togglePlay() }
        }
        miniNextBtn = bigButton("⏭", 20f).apply {
            minWidth = dp(64); minHeight = dp(64)
            setOnClickListener { seekNext() }
        }
        miniBar.addView(miniTitle); miniBar.addView(miniPlayBtn); miniBar.addView(miniNextBtn)
        updateMiniBarColor()
        browseScreen.addView(miniBar, browseScreen.indexOfChild(listView))
        root.addView(browseScreen)

        // --- now playing screen ---
        playerScreen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(14))
            setBackgroundColor(bg)
            visibility = View.GONE
        }
        // top row: 返回 left, 資料夾隨機 far right, same height (v10)
        val npTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        // v51: nav labels shortened (←FILE / →KARAOK, as requested);
        // both sit left in the top row like PC, shuffle stays far right
        val backBtn = bigButton("←FILE", 17f).apply {
            minWidth = dp(96); minHeight = dp(56)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { showPlayer(false) }
        }
        val karaBtn = bigButton("→KARAOK", 17f).apply {
            minWidth = dp(116); minHeight = dp(56)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(10) }
            setOnClickListener { enterKaraoke() }
        }
        // v11: two-state pill button — ON 「資料夾隨機」,
        // OFF 「資料夾順播」; rounded (pill) background
        npShuffleBtn = Button(this).apply {
            textSize = 15f
            minWidth = dp(140); minHeight = dp(56)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(56)
            ).apply { leftMargin = dp(10) }
            setOnClickListener { toggleFolderShuffle() }
        }
        npTopRow.addView(backBtn)
        npTopRow.addView(karaBtn)
        npTopRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        npTopRow.addView(npShuffleBtn)
        playerScreen.addView(npTopRow)
        // v56: "SongInfo" label removed (user ok'd dropping it
        // for space) — folder name now sits above the title
        val npHeadRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val coverBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(104), dp(104))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(card)
            }
        }
        npCoverPlaceholder = text("♪", 44f, sub).apply {
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        npCover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
        }
        coverBox.addView(npCoverPlaceholder)
        coverBox.addView(npCover)
        npHeadRow.addView(coverBox)
        val npHeadText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { leftMargin = dp(14) }
        }
        // v56: folder name above the title, small grey like PC
        // SongInfo (#np-folder 16px #999); long names ellipsize
        npFolder = text("", 16f, sub).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        npHeadText.addView(npFolder)
        npTitle = text("", 30f, Color.WHITE, true).apply { maxLines = 2 }
        npHeadText.addView(npTitle)
        npArtist = text("", 20f, sub).apply { maxLines = 1 }
        npHeadText.addView(npArtist)
        npHeadRow.addView(npHeadText)
        playerScreen.addView(npHeadRow)
        // lyric line uses the user-chosen karaoke color (v10)
        npLyric = text("", 26f, karaColor, true).apply {
            maxLines = 3
            setPadding(0, dp(18), 0, dp(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { enterKaraoke() }
        }
        playerScreen.addView(npLyric)
        playerScreen.addView(text("點歌詞進入 SpaceKara", 13f, sub).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        })
        npSeek = SeekBar(this).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(sb: SeekBar?) { seeking = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    seeking = false
                    controller?.seekTo(sb?.progress?.toLong() ?: 0)
                }
            })
        }
        playerScreen.addView(npSeek)
        npTime = text("0:00 / 0:00", 16f, sub)
        playerScreen.addView(npTime)

        // controls row: squeezed toward the left (v10), well clear
        // of the bottom-right camera area; shuffle moved to top row
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val prevBtn = bigButton("⏮", 22f).apply {
            minWidth = dp(62); minHeight = dp(72)
            layoutParams = LinearLayout.LayoutParams(dp(62), dp(72))
            setOnClickListener { controller?.seekToPreviousMediaItem() }
        }
        npPlayBtn = bigButton("▶", 28f).apply {
            minWidth = dp(84); minHeight = dp(84)
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(84))
                .apply { leftMargin = dp(6); rightMargin = dp(6) }
            setOnClickListener { togglePlay() }
        }
        val nextBtn = bigButton("⏭", 22f).apply {
            minWidth = dp(62); minHeight = dp(72)
            layoutParams = LinearLayout.LayoutParams(dp(62), dp(72))
            setOnClickListener { seekNext() }
        }
        // v11: repeat/loop button removed entirely
        controls.addView(prevBtn); controls.addView(npPlayBtn); controls.addView(nextBtn)
        playerScreen.addView(controls)
        val cacheRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val clearCacheBtn = bigButton("清除快取", 15f).apply {
            minWidth = dp(110); minHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)
            )
            setOnClickListener { confirmClearCache() }
        }
        cacheSizeText = text("", 13f, sub).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(10) }
        }
        cacheRow.addView(clearCacheBtn)
        cacheRow.addView(cacheSizeText)
        playerScreen.addView(cacheRow)
        root.addView(playerScreen)

        // --- karaoke screen: lyrics only, big type, tap = pause/resume ---
        karaokeScreen = FrameLayout(this).apply {
            // v37: text motion (scale/skew/slide) must not clip
            // lyric ends at parent bounds
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(bg)
            visibility = View.GONE
            isClickable = true
            // tap = pause/resume; vertical drag = scrub lyrics (see handler)
            setOnTouchListener { _, ev -> onKaraokeTouch(ev) }
        }
        // amplitude effect layer behind lyrics (glow / spectrum / ripple)
        karaEffectView = KaraokeEffectView(this).apply {
            template = effectTemplate
            tintColor = karaColor
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        karaokeScreen.addView(karaEffectView)
        karaColumn = LinearLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            // generous bottom/right padding keeps lyric text centered in
            // the safe area, away from the bottom-right camera obstruction
            setPadding(dp(28), dp(28), dp(28), dp(72))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        karaPrev = text("", 26f, Color.parseColor("#5A6472")).apply {
            gravity = Gravity.CENTER
            maxLines = 3
            setPadding(dp(12), 0, dp(12), 0)
        }
        karaCurrent = text("", 44f, karaColor, true).apply {
            gravity = Gravity.CENTER
            // v37: NO auto-shrink (user decision). AutoSize state
            // persisted across lines/tracks, so short lines and
            // whole next songs rendered small. Fixed 44sp; long
            // lines wrap instead. Horizontal padding + unclipped
            // parents keep motion variants from cutting text ends.
            maxLines = 4
            setPadding(dp(12), dp(20), dp(12), dp(20))
        }
        karaNext = text("", 30f, sub).apply {
            gravity = Gravity.CENTER
            maxLines = 3
            setPadding(dp(12), 0, dp(12), 0)
        }
        karaColumn.addView(karaPrev)
        karaColumn.addView(karaCurrent)
        karaColumn.addView(karaNext)
        karaokeScreen.addView(karaColumn)
        // v39: dash ghost layer (previous line flying out),
        // positioned over karaCurrent when a line change starts
        karaDashGhost = text("", 22f, karaColor, true).apply {
            gravity = Gravity.CENTER
            maxLines = 4
            setPadding(dp(12), dp(20), dp(12), dp(20))
            visibility = View.GONE
            // v43: fixed geometry identical to karaCurrent in
            // dash (full width x 168dp, centered). Never copy
            // karaCurrent's bounds at handoff: its height used
            // to depend on wrapped line count, so the ghost's
            // center/pivot jumped vertically near each line end.
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(168), Gravity.CENTER
            ).apply {
                // match karaColumn's 28dp side padding so the
                // ghost wraps at exactly the same width
                leftMargin = dp(28); rightMargin = dp(28)
            }
        }
        karaokeScreen.addView(karaDashGhost)
        // scrub list: 7 rows shown only while drag-scrubbing lyrics,
        // center row = focused line; bottom padding keeps rows clear of
        // the bottom-right camera obstruction
        karaScrubList = LinearLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(72))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        karaScrubRows = (0 until 7).map { i ->
            val center = i == 3
            text("", if (center) 36f else 24f,
                if (center) karaColor else sub, center).apply {
                gravity = Gravity.CENTER
                maxLines = 3
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(72)
                )
                if (!center) alpha = 0.55f
            }
        }
        karaScrubRows.forEach { karaScrubList.addView(it) }
        karaokeScreen.addView(karaScrubList)
        karaScrubTime = text("", 20f, karaColor, true).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply { topMargin = dp(56) }
        }
        karaokeScreen.addView(karaScrubTime)
        // page icon, top-left: go to now-playing/settings; (never bottom-right camera
        // area); only visible while paused (v10), hidden while playing
        karaExitBtn = Button(this).apply {
            // v12: page icon — tapping goes to the now-playing /
            // settings page (karaoke is the default screen now)
            text = "SongInfo"
            textSize = 16f
            setTextColor(sub)
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_page, 0, 0, 0)
            setBackgroundColor(Color.TRANSPARENT)
            minWidth = dp(64); minHeight = dp(64)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
            setOnClickListener { exitKaraokeToPlayer() }
        }
        karaokeScreen.addView(karaExitBtn)
        // effect template switch, top-right (never bottom-right camera
        // area); consumes its own tap so it won't pause/resume
        karaEffectBtn = Button(this).apply {
            textSize = 16f
            setTextColor(sub)
            setBackgroundColor(Color.TRANSPARENT)
            minWidth = dp(104); minHeight = dp(64)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            )
            setOnClickListener { cycleEffectTemplate() }
        }
        updateEffectButton()
        karaokeScreen.addView(karaEffectBtn)
        // v21: per-song lyrics on/off, bottom-LEFT while paused
        // (bottom-right is the outer-screen camera obstruction).
        // For songs whose matched lyrics are wrong: off shows the
        // no-lyrics title effect screen instead.
        karaLyricsBtn = Button(this).apply {
            textSize = 16f
            setTextColor(sub)
            setBackgroundColor(Color.TRANSPARENT)
            minWidth = dp(104); minHeight = dp(64)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply { leftMargin = dp(8); bottomMargin = dp(8) }
            setOnClickListener { toggleLyricsForCurrentSong() }
        }
        updateLyricsButton()
        karaokeScreen.addView(karaLyricsBtn)
        // v24: font button moved from SongInfo to SpaceKara,
        // bottom-LEFT above 「關閉歌詞」 while paused
        // (bottom-right is the outer-screen camera obstruction).
        karaFontBtn = Button(this).apply {
            // v25: text only, no icon, no border / frame / background
            text = "字體"
            textSize = 18f
            setTextColor(sub)
            background = null
            stateListAnimator = null
            minWidth = 0; minHeight = 0
            minimumWidth = 0; minimumHeight = 0
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply { leftMargin = dp(8); bottomMargin = dp(72) }
            setOnClickListener { showFontPicker() }
        }
        karaokeScreen.addView(karaFontBtn)
        // v25: color circle moved from FileSetting to SpaceKara,
        // bottom-LEFT above 「字體」 (stack: circle / 字體 / 關閉歌詞),
        // paused-only like the other karaoke chrome.
        colorCircleBtn = Button(this).apply {
            text = ""
            minWidth = dp(56); minHeight = dp(56)
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(56),
                Gravity.BOTTOM or Gravity.START
            ).apply { leftMargin = dp(16); bottomMargin = dp(120) }
            setOnClickListener { showKaraokeColorPicker() }
        }
        updateColorCircle()
        karaokeScreen.addView(colorCircleBtn)
        karaPaused = text("⏸ 已暫停", 18f, sub).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply { topMargin = dp(18) }
        }
        karaokeScreen.addView(karaPaused)
        // brief ⏮/⏭ feedback for double-tap track skip
        karaSkip = text("", 64f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        karaokeScreen.addView(karaSkip)
        // long-press progress ring (track change), above lyrics
        karaHoldRing = KaraokeHoldRingView(this).apply {
            ringColor = karaColor
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        karaokeScreen.addView(karaHoldRing)
        root.addView(karaokeScreen)

        applyKaraokeFont()
        setContentView(root)
    }

    // ---------- karaoke font (v16, bundled fonts v17) ----------
    // v16 system family names all resolved to the same Noto on the
    // user's phone, so v17 bundles real OFL fonts in assets/fonts/
    // (Kaisei Tokumin / Zen Maru Gothic / Yusei Magic, subset to
    // kana+kanji+latin, missing glyphs fall back to system).

    private data class FontPreset(val key: String, val label: String, val asset: String?)

    private val fontPresets = listOf(
        FontPreset("default", "預設（黑體）", null),
        FontPreset("mincho", "明朝體", "fonts/KaiseiTokumin-Regular.ttf"),
        FontPreset("maru", "圓體", "fonts/ZenMaruGothic-Regular.ttf"),
        FontPreset("hand", "手寫風", "fonts/YuseiMagic-Regular.ttf")
    )

    /** Map v16 preset keys onto v17 bundled equivalents. */
    private fun normalizeFontKey(key: String): String = when (key) {
        "serif" -> "mincho"
        "cursive" -> "hand"
        "sans", "sans-medium", "monospace" -> "default"
        else -> key
    }

    /** Bundled asset fonts are copied to internal storage once and
     *  loaded from file (works whether the APK stores them
     *  compressed or not). */
    private fun assetTypeface(assetPath: String): Typeface? = try {
        val dir = File(filesDir, "bundled_fonts").apply { mkdirs() }
        val dest = File(dir, assetPath.substringAfterLast('/'))
        val assetSize = assets.openFd(assetPath).use { it.length }
        if (!dest.exists() || dest.length() != assetSize) {
            assets.open(assetPath).use { input ->
                dest.outputStream().use { input.copyTo(it) }
            }
        }
        Typeface.createFromFile(dest)
    } catch (e: Exception) {
        // openFd fails on compressed assets; fall back to a plain
        // stream copy without the size check.
        try {
            val dir = File(filesDir, "bundled_fonts").apply { mkdirs() }
            val dest = File(dir, assetPath.substringAfterLast('/'))
            if (!dest.exists() || dest.length() == 0L) {
                assets.open(assetPath).use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                }
            }
            Typeface.createFromFile(dest)
        } catch (e2: Exception) {
            null
        }
    }

    private fun customFontFile(): File? =
        listOf("ttf", "otf", "ttc").map { File(filesDir, "custom_font.$it") }
            .firstOrNull { it.exists() && it.length() > 0 }

    private fun resolveTypeface(key: String): Typeface? = try {
        when (val k = normalizeFontKey(key)) {
            "custom" -> customFontFile()?.let { Typeface.createFromFile(it) }
            else -> fontPresets.firstOrNull { it.key == k }?.asset
                ?.let { assetTypeface(it) }
        }
    } catch (e: Exception) {
        null
    }

    private fun currentFontLabel(): String = when (fontKey) {
        "custom" -> customFontName.ifBlank { "自訂字體" }
        else -> fontPresets.firstOrNull { it.key == normalizeFontKey(fontKey) }?.label ?: "預設（黑體）"
    }

    /** Apply chosen font to karaoke lines, scrub rows and the
     *  now-playing lyric line. No-lyrics title/artist/folder reuse
     *  the karaoke line views, so they follow automatically. */
    private fun applyKaraokeFont() {
        val tf = karaTypeface ?: Typeface.DEFAULT
        karaPrev.setTypeface(tf, Typeface.NORMAL)
        karaCurrent.setTypeface(tf, Typeface.BOLD)
        if (::karaDashGhost.isInitialized)
            karaDashGhost.setTypeface(tf, Typeface.BOLD)
        karaNext.setTypeface(tf, Typeface.NORMAL)
        karaScrubTime.setTypeface(tf, Typeface.BOLD)
        karaScrubRows.forEachIndexed { i, row ->
            row.setTypeface(tf, if (i == 3) Typeface.BOLD else Typeface.NORMAL)
        }
        npLyric.setTypeface(tf, Typeface.BOLD)
    }

    private fun selectFont(key: String) {
        fontKey = key
        karaTypeface = resolveTypeface(key)
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putString("kara_font_key", key).apply()
        applyKaraokeFont()
    }

    private fun showFontPicker() {
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        var dialog: AlertDialog? = null
        fun addRow(label: String, tf: Typeface?, selected: Boolean, onClick: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(12), dp(10), dp(12))
                isClickable = true
                setOnClickListener { onClick() }
            }
            row.addView(text(if (selected) "✓" else "", 18f, karaColor, true).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34),
                    ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            row.addView(text(label, 18f).apply {
                layoutParams = LinearLayout.LayoutParams(dp(110),
                    ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            row.addView(text("歌詞 あいうえお", 20f, sub).apply {
                setTypeface(tf ?: Typeface.DEFAULT, Typeface.NORMAL)
            })
            list.addView(row)
        }
        for (preset in fontPresets) {
            addRow(preset.label, resolveTypeface(preset.key),
                normalizeFontKey(fontKey) == preset.key) {
                selectFont(preset.key)
                dialog?.dismiss()
            }
        }
        if (customFontFile() != null) {
            addRow(customFontName.ifBlank { "自訂字體" },
                resolveTypeface("custom"), fontKey == "custom") {
                selectFont("custom")
                dialog?.dismiss()
            }
        }
        addRow("選擇字體檔…", null, false) {
            dialog?.dismiss()
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                    "font/ttf", "font/otf", "application/x-font-ttf",
                    "application/x-font-otf", "application/octet-stream"))
            }
            try {
                startActivityForResult(intent, 3)
            } catch (e: Exception) {
                Toast.makeText(this, "找不到檔案選擇器", Toast.LENGTH_SHORT).show()
            }
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("歌詞字體（目前：${currentFontLabel()}）")
            .setView(list)
            .setPositiveButton("完成", null)
            .create()
        dialog.show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 3 || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        io.execute {
            val result = importCustomFont(uri)
            handler.post {
                if (result != null) {
                    customFontName = result
                    getSharedPreferences("settings", MODE_PRIVATE).edit()
                        .putString("kara_font_name", result).apply()
                    selectFont("custom")
                    Toast.makeText(this, "已套用字體：$result", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "這個檔案不是有效的字體，已保留原字體",
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Copy picked font into internal storage after validating its
     *  header and that Android can load it. Returns display name on
     *  success, null on failure (previous font untouched). */
    private fun importCustomFont(uri: Uri): String? {
        var displayName = "自訂字體"
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME),
                null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                }
            }
        } catch (e: Exception) { /* keep fallback name */ }
        val ext = displayName.substringAfterLast('.', "").lowercase()
            .takeIf { it in listOf("ttf", "otf", "ttc") } ?: "ttf"
        val tmp = File(filesDir, "custom_font_import.tmp")
        return try {
            val input = contentResolver.openInputStream(uri) ?: return null
            input.use { ins -> tmp.outputStream().use { ins.copyTo(it) } }
            if (tmp.length() < 4) return null
            val magic = ByteArray(4)
            tmp.inputStream().use { it.read(magic) }
            val magicStr = String(magic, Charsets.US_ASCII)
            val magicInt = ((magic[0].toInt() and 0xFF) shl 24) or
                ((magic[1].toInt() and 0xFF) shl 16) or
                ((magic[2].toInt() and 0xFF) shl 8) or (magic[3].toInt() and 0xFF)
            val validMagic = magicInt == 0x00010000 || magicStr == "OTTO" ||
                magicStr == "true" || magicStr == "ttcf" || magicStr == "typ1"
            if (!validMagic) return null
            // must actually load as a typeface
            Typeface.createFromFile(tmp)
            val dest = File(filesDir, "custom_font.$ext")
            listOf("ttf", "otf", "ttc").forEach {
                val f = File(filesDir, "custom_font.$it")
                if (f != dest) f.delete()
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            displayName
        } catch (e: Exception) {
            null
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun showPlayer(show: Boolean) {
        playerScreen.visibility = if (show) View.VISIBLE else View.GONE
        browseScreen.visibility = if (show) View.GONE else View.VISIBLE
        if (show) refreshCacheSize()
    }

    // ---------- karaoke color ----------

    private fun updateColorCircle() {
        if (!::colorCircleBtn.isInitialized) return
        colorCircleBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(karaColor)
            setStroke(dp(3), Color.WHITE)
        }
    }

    /** v23: now-playing bar = darker shade of chosen main color. */
    private fun updateMiniBarColor() {
        if (!::miniBar.isInitialized) return
        val hsv = FloatArray(3)
        Color.colorToHSV(karaColor, hsv)
        // darker shade: cap value so white text stays readable
        val dark = Color.HSVToColor(floatArrayOf(
            hsv[0], (hsv[1] * 0.85f).coerceIn(0f, 1f),
            (hsv[2] * 0.38f).coerceIn(0.12f, 0.38f)
        ))
        miniBar.setBackgroundColor(dark)
        miniTitle.setTextColor(Color.WHITE)
        miniPlayBtn.setBackgroundColor(Color.TRANSPARENT)
        miniNextBtn.setBackgroundColor(Color.TRANSPARENT)
        miniPlayBtn.setTextColor(Color.WHITE)
        miniNextBtn.setTextColor(Color.WHITE)
    }

    private fun applyKaraokeColor() {
        updateColorCircle()
        updateMiniBarColor()
        npLyric.setTextColor(karaColor)
        karaCurrent.setTextColor(karaColor)
        if (::karaDashGhost.isInitialized)
            karaDashGhost.setTextColor(karaColor)
        karaHoldRing.ringColor = karaColor
        karaScrubTime.setTextColor(karaColor)
        karaScrubRows.getOrNull(3)?.setTextColor(karaColor)
        karaEffectView.tintColor = karaColor
        updateEffectButton()
        updateLyricsButton()
    }

    /** Preset swatches for the karaoke current-line color. */
    private fun showKaraokeColorPicker() {
        val presets = listOf(
            "綠色" to "#4ADE80", "粉紅" to "#F472B6",
            "青色" to "#22D3EE", "黃色" to "#FACC15",
            "橘色" to "#FB923C", "紫色" to "#C084FC",
            "紅色" to "#F87171", "白色" to "#FFFFFF"
        )
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }
        var dialog: AlertDialog? = null
        presets.chunked(4).forEach { rowPresets ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            for ((name, hex) in rowPresets) {
                val c = Color.parseColor(hex)
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                val swatch = Button(this).apply {
                    text = if (c == karaColor) "✓" else ""
                    textSize = 20f
                    setTextColor(Color.parseColor("#101216"))
                    minWidth = dp(60); minHeight = dp(60)
                    layoutParams = LinearLayout.LayoutParams(dp(60), dp(60))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(c)
                        setStroke(dp(3), if (c == karaColor) Color.WHITE else sub)
                    }
                    setOnClickListener {
                        karaColor = c
                        getSharedPreferences("settings", MODE_PRIVATE).edit()
                            .putInt("kara_color", c).apply()
                        applyKaraokeColor()
                        dialog?.dismiss()
                    }
                }
                cell.addView(swatch)
                cell.addView(text(name, 14f, sub).apply { gravity = Gravity.CENTER })
                row.addView(cell)
            }
            grid.addView(row)
        }
        // v10: hue slider (rainbow bar) + brightness slider for
        // custom colors, with live preview; applied immediately
        // and persisted, presets above still work.
        val hsv = FloatArray(3)
        Color.colorToHSV(karaColor, hsv)
        var hue = hsv[0]
        var bright = hsv[2].coerceIn(0.35f, 1f)
        val preview = Button(this).apply {
            text = "預覽"
            textSize = 16f
            setTextColor(Color.parseColor("#101216"))
            minWidth = dp(72); minHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(48))
                .apply { leftMargin = dp(12) }
        }
        fun refreshPreview() {
            preview.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(karaColor)
                setStroke(dp(3), Color.WHITE)
            }
        }
        fun applySliderColor() {
            karaColor = Color.HSVToColor(floatArrayOf(hue, 0.85f, bright))
            getSharedPreferences("settings", MODE_PRIVATE).edit()
                .putInt("kara_color", karaColor).apply()
            applyKaraokeColor()
            refreshPreview()
        }
        fun sliderBar(colors: IntArray, max: Int, progress: Int,
                      onChange: (Int) -> Unit): SeekBar =
            SeekBar(this).apply {
                this.max = max
                this.progress = progress
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT, colors
                ).apply { cornerRadius = dp(14).toFloat() }
                progressDrawable = ColorDrawable(Color.TRANSPARENT)
                thumb = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                    setStroke(dp(3), Color.parseColor("#101216"))
                    setSize(dp(30), dp(30))
                }
                layoutParams = LinearLayout.LayoutParams(
                    0, dp(44), 1f
                ).apply { topMargin = dp(8); bottomMargin = dp(8) }
                setPadding(dp(16), 0, dp(16), 0)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        sb: SeekBar?, p: Int, fromUser: Boolean
                    ) { if (fromUser) onChange(p) }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
        val rainbow = intArrayOf(
            Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN,
            Color.BLUE, Color.MAGENTA, Color.RED
        )
        val hueRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hueRow.addView(text("色相", 15f, sub))
        hueRow.addView(sliderBar(rainbow, 360, hue.toInt()) { p ->
            hue = p.toFloat(); applySliderColor()
        })
        hueRow.addView(preview)
        grid.addView(hueRow)
        val brightRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        brightRow.addView(text("明暗", 15f, sub))
        brightRow.addView(sliderBar(
            intArrayOf(Color.parseColor("#222222"), Color.WHITE),
            65, ((bright - 0.35f) * 100).toInt()
        ) { p ->
            bright = 0.35f + p / 100f; applySliderColor()
        })
        // spacer matching preview width so both bars align
        brightRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(84), 1)
        })
        grid.addView(brightRow)
        refreshPreview()
        dialog = AlertDialog.Builder(this)
            .setTitle("卡拉OK文字顏色")
            .setView(grid)
            .setPositiveButton("完成", null)
            .create()
        dialog.show()
    }

    // ---------- karaoke mode ----------

    private fun enterKaraoke() {
        // No synced lyrics is fine: karaoke shows title + artist and
        // effects still run; tap/long-press gestures still work.
        karaokeScreen.visibility = View.VISIBLE
        karaDisplayedIndex = Int.MIN_VALUE
        requestRecordPermissionIfNeeded()
        updateKaraokeKeepAwake(controller?.isPlaying == true)
        updateEffectsActive()
        val curId = controller?.currentMediaItem?.mediaId?.toLongOrNull()
        updateLyricsButton()
        if (lyricsOffForCurrent() || lyricLines.isEmpty() || lyricSongId != curId)
            showKaraokeTitleArtist()
        else refreshLyricDisplay()
    }

    /** Karaoke fallback when a song has no synced lyrics:
     *  song title, newline, artist name, big and centered. */
    private fun showKaraokeTitleArtist() {
        val item = controller?.currentMediaItem
        val song = item?.mediaId?.toLongOrNull()?.let { songById[it] }
        val title = song?.title ?: item?.mediaMetadata?.title?.toString()
            ?: npTitle.text.toString()
        val artist = song?.let { Lyrics.displayArtist(it) }
            ?.takeIf { it.isNotBlank() }
            ?: item?.mediaMetadata?.artist?.toString()
            ?: npArtist.text.toString()
        // folder name (small, same style as artist) above the title
        val folderName = song?.folder?.trim('/')?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() } ?: ""
        // v46: dash title screen = exactly the other
        // templates' three lines (folder/artist 30sp, title
        // 44sp, same padding/line spacing as glow), laid out
        // at natural size so long titles wrap normally;
        // breathing only scales 1.0 -> 1.2 -> 1.0.
        dashTitleMode = effectTemplate == FxTemplate.DASH
        karaPrev.textSize = 30f
        karaCurrent.textSize = karaCurrentTextSize()
        karaNext.textSize = 30f
        karaPrev.text = folderName
        karaCurrent.text = title
        karaNext.text =
            if (artist.isNotBlank() && artist != "<unknown>") artist else ""
        karaCurrentIndex = -1
        karaDisplayedIndex = Int.MIN_VALUE
        // v27: no-lyrics title gets the same motion-graphics
        // entrance, variant advancing per title shown
        applyDashVisibility()
        if (effectTemplate == FxTemplate.STARLIGHT &&
            karaokeScreen.visibility == View.VISIBLE
        ) animateStarEntrance(starTitleCounter++, 1950L) // v28: 3x slower
        else if (dashTitleMode &&
            karaokeScreen.visibility == View.VISIBLE
        ) {
            // breathing loop while playing; paused stays settled
            // at 1.0 and updateEffectsActive restarts it on play
            if (controller?.isPlaying == true) startDashTitleBreathing()
            else resetStarTextMotion()
        }
    }

    // ---------- v21: per-song lyrics on/off ----------

    private fun currentSongId(): Long? =
        controller?.currentMediaItem?.mediaId?.toLongOrNull()

    private fun lyricsOffForCurrent(): Boolean =
        currentSongId()?.let { it in lyricsOffIds } == true

    private fun updateLyricsButton() {
        if (!::karaLyricsBtn.isInitialized) return
        karaLyricsBtn.text = if (lyricsOffForCurrent()) "開啟歌詞" else "關閉歌詞"
        karaLyricsBtn.setTextColor(karaColor)
    }

    private fun toggleLyricsForCurrentSong() {
        val id = currentSongId() ?: return
        if (id in lyricsOffIds) lyricsOffIds.remove(id) else lyricsOffIds.add(id)
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putStringSet("lyrics_off_ids", lyricsOffIds.map { it.toString() }.toSet())
            .apply()
        updateLyricsButton()
        karaDisplayedIndex = Int.MIN_VALUE
        karaColumn.animate().cancel()
        karaColumn.alpha = 1f
        karaColumn.translationY = 0f
        resetStarTextMotion()
        if (lyricsOffForCurrent()) {
            npLyric.text = "歌詞已關閉"
            showKaraokeTitleArtist()
        } else if (lyricLines.isEmpty()) {
            npLyric.text = "無歌詞"
            showKaraokeTitleArtist()
        } else {
            refreshLyricDisplay()
        }
    }

    private fun hideKaraoke() {
        cancelKaraHold()
        karaScrubbing = false
        karaScrubList.visibility = View.GONE
        karaScrubTime.visibility = View.GONE
        karaColumn.visibility = View.VISIBLE
        karaokeScreen.visibility = View.GONE
        updateEffectsActive()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** Page icon: karaoke -> now-playing/settings page. */
    private fun exitKaraokeToPlayer() {
        hideKaraoke()
        showPlayer(true)
    }

    /** Back from karaoke -> browse list. */
    private fun exitKaraokeToBrowse() {
        hideKaraoke()
        showPlayer(false)
    }

    private fun updateKaraokeKeepAwake(playing: Boolean) {
        if (karaokeScreen.visibility == View.VISIBLE && playing)
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        karaPaused.visibility =
            if (karaokeScreen.visibility == View.VISIBLE && !playing)
                View.VISIBLE else View.GONE
        // v10: exit ✕ + template switch only while paused; while
        // playing they fade out and stop intercepting touches.
        // Tapping to pause brings them back.
        val showChrome =
            karaokeScreen.visibility == View.VISIBLE && !playing
        for (btn in listOf<View>(karaExitBtn, karaEffectBtn, karaLyricsBtn, karaFontBtn, colorCircleBtn)) {
            btn.animate().cancel()
            if (showChrome) {
                btn.visibility = View.VISIBLE
                btn.alpha = 0f
                btn.animate().alpha(1f).setDuration(180).start()
            } else {
                btn.animate().alpha(0f).setDuration(180)
                    .withEndAction { btn.visibility = View.GONE }.start()
            }
        }
    }

    // ---------- karaoke amplitude effects ----------

    private fun updateEffectButton() {
        karaEffectBtn.text = "✨ ${FxTemplate.NAMES[effectTemplate]}"
        karaEffectBtn.setTextColor(karaColor)
    }

    private fun cycleEffectTemplate() {
        effectTemplate = when (effectTemplate) {
            FxTemplate.GLOW -> FxTemplate.SPECTRUM
            FxTemplate.SPECTRUM -> FxTemplate.RIPPLE
            FxTemplate.RIPPLE -> FxTemplate.STARLIGHT
            FxTemplate.STARLIGHT -> FxTemplate.DASH
            else -> FxTemplate.GLOW // v12: no OFF in the cycle
        }
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putInt("kara_effect", effectTemplate).apply()
        karaEffectView.template = effectTemplate
        updateEffectButton()
        // v13: glow lyric offset differs; refresh line right away.
        // Reset displayed index so switching doesn't animate a jump.
        karaDisplayedIndex = Int.MIN_VALUE
        karaColumn.animate().cancel()
        karaColumn.alpha = 1f
        karaColumn.translationY = 0f
        resetStarTextMotion()
        // v44: refreshLyricDisplay no-ops on the title screen,
        // so rebuild it explicitly (three lines / breathing
        // when switching into dash, plain title otherwise)
        if (lyricLines.isEmpty() || lyricsOffForCurrent())
            showKaraokeTitleArtist()
        else refreshLyricDisplay()
        requestRecordPermissionIfNeeded()
        updateEffectsActive()
        Toast.makeText(
            this, "動態效果：${FxTemplate.NAMES[effectTemplate]}", Toast.LENGTH_SHORT
        ).show()
    }

    // ---------- v27 starlight motion-graphics text ----------

    /** Per-character rise+fade span for the stagger variant. */
    private class RiseSpan : CharacterStyle(), UpdateAppearance {
        var dy: Int = 0
        var alpha: Int = 255
        override fun updateDrawState(tp: TextPaint) {
            tp.alpha = alpha
            tp.baselineShift = dy
        }
    }

    /** Cancel any entrance and restore the settled text state.
     *  [keepGhost] preserves the dash fly-out layer (used when a
     *  new dash line starts while the old one is still exiting). */
    private fun resetStarTextMotion(keepGhost: Boolean = false) {
        starAnimator?.cancel()
        starAnimator = null
        dashAnimator?.cancel()
        dashAnimator = null
        if (!keepGhost) {
            dashGhostAnimator?.cancel()
            dashGhostAnimator = null
            if (::karaDashGhost.isInitialized) {
                karaDashGhost.visibility = View.GONE
                karaDashGhost.alpha = 0f
                karaDashGhost.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                karaDashGhost.setTextColor(karaColor)
            }
        }
        // v46: dash title breathing scales the whole column
        // 1.0 -> 1.2; settling returns it to 1.0 (natural
        // size, same as other templates) around its center
        if (::karaColumn.isInitialized) {
            karaColumn.scaleX = 1f; karaColumn.scaleY = 1f
        }
        if (!::karaCurrent.isInitialized) return
        karaCurrent.alpha = 1f
        karaCurrent.textSize = karaCurrentTextSize()
        karaCurrent.scaleX = 1f; karaCurrent.scaleY = 1f
        karaCurrent.translationX = 0f; karaCurrent.translationY = 0f
        karaCurrent.rotation = 0f; karaCurrent.rotationY = 0f
        karaCurrent.letterSpacing = 0f
        karaCurrent.setTextColor(karaColor)
        karaCurrent.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        karaCurrent.paint.textSkewX = 0f
        karaCurrent.clipBounds = null
        // strip stagger spans back to plain text
        val t = karaCurrent.text
        if (t is Spanned) karaCurrent.text = t.toString()
        karaCurrent.invalidate()
        if (::karaPrev.isInitialized) {
            karaPrev.alpha = 1f; karaPrev.translationY = 0f
        }
        if (::karaNext.isInitialized) {
            karaNext.alpha = 1f; karaNext.translationY = 0f
        }
    }

    /** v38 dash: only current line; prev/next keep layout space.
     *  v41: dash text must fly out around the exact screen
     *  center. The normal column biases up (bottom padding 72
     *  for the camera corner, prev/next heights differ), so in
     *  dash use symmetric padding and equal invisible prev/next
     *  heights: karaCurrent's center == screen center. */
    private fun applyDashVisibility() {
        if (!::karaPrev.isInitialized) return
        val dash = effectTemplate == FxTemplate.DASH
        // v44: dash lyrics = current line only, but the dash
        // title screen (no lyrics / lyrics off) shows all
        // three lines like the other templates
        val dashTitle = dash && dashTitleMode
        val vis = if (dash && !dashTitle) View.INVISIBLE else View.VISIBLE
        karaPrev.visibility = vis
        karaNext.visibility = vis
        if (::karaColumn.isInitialized) {
            // v47: dash title uses EXACTLY the glow/other
            // templates' column padding (28/28/28/72). The
            // v46 wider 80dp side padding narrowed the wrap
            // width (folder wrapped to 2 lines, title to 3)
            // and symmetric 28/28 shifted the group center
            // down vs glow. At the 1.2 breathing peak lines
            // may slightly overflow, same as natural scaling.
            if (dash && !dashTitle)
                karaColumn.setPadding(dp(28), dp(28), dp(28), dp(28))
            else karaColumn.setPadding(dp(28), dp(28), dp(28), dp(72))
        }
        for (v in listOf(karaPrev, karaNext)) {
            val lp = v.layoutParams as? LinearLayout.LayoutParams
                ?: LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
            // v47: title mode = wrap-content width AND height,
            // identical to glow/other templates (v46 forced
            // MATCH_PARENT width, changing wrap points).
            // Only dash-with-lyrics keeps equal 64dp heights.
            val h = if (dash && !dashTitle) dp(64)
                else ViewGroup.LayoutParams.WRAP_CONTENT
            val w = ViewGroup.LayoutParams.WRAP_CONTENT
            if (lp.height != h || lp.width != w) {
                lp.height = h; lp.width = w
                v.layoutParams = lp
            }
        }
        // v43: karaCurrent gets a FIXED height in dash. Root
        // cause of the upward jitter near each line end: its
        // wrap-content height changed with the wrapped line
        // count (1 vs 2 rows), and the ghost copied those
        // bounds before layout, so center Y and scale pivot
        // shifted in one frame at handoff. Fixed 168dp (fits
        // 4 rows at 22sp + padding) keeps center/pivot
        // identical for every line and for the ghost.
        val clp = karaCurrent.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
        // v47: dash title current line also wrap-content
        // width like glow; only dash-with-lyrics is full width
        val cw = if (dash && !dashTitle)
            ViewGroup.LayoutParams.MATCH_PARENT
            else ViewGroup.LayoutParams.WRAP_CONTENT
        val ch = if (dash && !dashTitle) dp(168)
            else ViewGroup.LayoutParams.WRAP_CONTENT
        if (clp.width != cw || clp.height != ch) {
            clp.width = cw; clp.height = ch
            karaCurrent.layoutParams = clp
        }
        centerDashPivots()
    }

    /** v41: scale pivot = exact center of the text view (which
     *  applyDashVisibility centers on screen); no vertical drift
     *  during dash flight, so fly-out stays centered. */
    private fun centerDashPivots() {
        if (::karaCurrent.isInitialized && karaCurrent.width > 0) {
            karaCurrent.pivotX = karaCurrent.width / 2f
            karaCurrent.pivotY = karaCurrent.height / 2f
        }
        if (::karaDashGhost.isInitialized && karaDashGhost.width > 0) {
            karaDashGhost.pivotX = karaDashGhost.width / 2f
            karaDashGhost.pivotY = karaDashGhost.height / 2f
        }
    }

    /**
     * v44 dash title screen (no lyrics / lyrics off): the
     * three lines breathe as one group around the same
     * center as glow — scale 1.0 -> 1.2 -> 1.0, looping
     * (v46: natural-size layout like glow, gentle scale).
     * Cosine easing gives smooth ease-in-out at
     * both ends (velocity zero at 1.0 and at 1.2, no snap
     * at the loop
     * point); one full cycle is 7 s (3.5 s up, 3.5 s down).
     * The column fills the screen with the glow padding
     * (28/28/28/72) and centered gravity; the pivot sits at
     * the group's center (22dp above screen center) so the
     * group never drifts while scaling.
     * Stored in dashAnimator so every existing cancel path
     * (line change, template switch, pause, hide) stops it.
     */
    private fun startDashTitleBreathing() {
        if (!::karaColumn.isInitialized) return
        dashAnimator?.cancel()
        dashGhostAnimator?.cancel()
        dashGhostAnimator = null
        if (::karaDashGhost.isInitialized) {
            karaDashGhost.visibility = View.GONE
            karaDashGhost.alpha = 0f
        }
        karaCurrent.alpha = 1f
        karaCurrent.scaleX = 1f; karaCurrent.scaleY = 1f
        karaCurrent.translationX = 0f; karaCurrent.translationY = 0f
        karaPrev.alpha = 1f; karaPrev.translationY = 0f
        karaNext.alpha = 1f; karaNext.translationY = 0f
        karaColumn.alpha = 1f
        karaColumn.translationY = 0f
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 7000L // full 1.0 -> 1.2 -> 1.0 cycle
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { va ->
                if (karaColumn.width > 0) {
                    // v47: pivot = the three-line group's center
                    // under glow padding (28 top / 72 bottom),
                    // i.e. 22dp above screen center, so breathing
                    // scales around the same center glow uses
                    // instead of drifting the group up/down.
                    karaColumn.pivotX = karaColumn.width / 2f
                    karaColumn.pivotY = karaColumn.height / 2f - dp(22)
                }
                val phase = va.animatedValue as Float
                val e = 0.5f - 0.5f *
                    kotlin.math.cos(phase * 2.0 * Math.PI).toFloat()
                val sc = 1f + 0.2f * e
                karaColumn.scaleX = sc; karaColumn.scaleY = sc
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationCancel(a: android.animation.Animator) {
                    if (dashAnimator === this@apply) dashAnimator = null
                }
            })
        }
        dashAnimator = anim
        anim.start()
    }

    /**
     * v39 dash: hand the outgoing line to the ghost layer, which
     * keeps flying out for the extended +1.5 s (scale -> ~2.9,
     * fade to 0) while the new line flies in on karaCurrent.
     * Call BEFORE applyTexts() replaces karaCurrent's text.
     */
    private fun startDashGhost() {
        if (!::karaDashGhost.isInitialized) return
        val oldText = karaCurrent.text?.toString() ?: ""
        if (oldText.isBlank() || oldText == "♪" ||
            karaCurrent.alpha <= 0.05f
        ) return
        dashGhostAnimator?.cancel()
        karaDashGhost.text = oldText
        karaDashGhost.textSize = 22f
        karaDashGhost.setTextColor(karaColor)
        // v43: ghost geometry is fixed at creation (same as
        // karaCurrent in dash); do not copy current bounds.
        val fromScale = karaCurrent.scaleX.coerceAtLeast(0.3f)
        val fromAlpha = karaCurrent.alpha
        val fromTy = 0f // v41: centered fly-out, no up-drift
        karaDashGhost.scaleX = fromScale; karaDashGhost.scaleY = fromScale
        karaDashGhost.alpha = fromAlpha
        karaDashGhost.translationY = fromTy
        karaDashGhost.visibility = View.VISIBLE
        centerDashPivots()
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1500L // extended end: +1.5 s past the boundary
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { va ->
                centerDashPivots()
                val f = va.animatedValue as Float
                // v42: accelerating exit whose start velocity
                // matches the cruise velocity (no slow-down)
                val delta = (2.9f - fromScale).coerceAtLeast(0.2f)
                val p = (dashCruiseVel * 1.5f / delta)
                    .coerceIn(0.15f, 0.65f)
                val e = p * f + (1f - p) * f * f * f
                val sc = fromScale + (2.9f - fromScale) * e
                karaDashGhost.scaleX = sc; karaDashGhost.scaleY = sc
                karaDashGhost.alpha =
                    fromAlpha * (1f - Math.pow(f.toDouble(), 1.4).toFloat())
                karaDashGhost.translationY = 0f // v41: stay centered
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    if (dashGhostAnimator === this@apply) {
                        dashGhostAnimator = null
                        karaDashGhost.visibility = View.GONE
                        karaDashGhost.alpha = 0f
                    }
                }
                override fun onAnimationCancel(a: android.animation.Animator) {
                    if (dashGhostAnimator === this@apply) {
                        dashGhostAnimator = null
                        karaDashGhost.visibility = View.GONE
                        karaDashGhost.alpha = 0f
                    }
                }
            })
        }
        dashGhostAnimator = anim
        anim.start()
    }

    /**
     * v39 dash line timeline: the text NEVER stops. Continuous
     * flight from far (scale .3) through readable size and out
     * past the screen (scale ~2.9), with the end extended
     * +1.5 s beyond the nominal next-line boundary — at the
     * boundary the line is handed to the ghost layer (see
     * startDashGhost) so old and new lines cross in flight.
     * Phases (velocity > 0 throughout, no hold plateau):
     * entrance fade-in (<=1.5 s) scale .3->1, cruise push-in
     * scale 1->1.35 until the boundary, exit scale 1.35->2.9
     * + fade-out over the extended 1.5 s.
     * gapMs<=0 (last line / unknown gap): fly in, then a very
     * slow continuous push-in (still never fully stops).
     * v44: the no-lyrics title no longer uses this; it
     * breathes three lines via startDashTitleBreathing().
     */
    private fun animateDashLine(gapMs: Long) {
        resetStarTextMotion(keepGhost = true)
        applyDashVisibility()
        // v50: set the entrance start state synchronously.
        // resetStarTextMotion leaves alpha=1/scale=1 and the
        // animator's first update only arrives next vsync, so
        // the new line flashed full-size for one frame (then
        // vanished into the fade-in) at every line change.
        karaCurrent.alpha = 0f
        karaCurrent.scaleX = 0.3f; karaCurrent.scaleY = 0.3f
        karaCurrent.translationY = 0f
        val fadeIn = if (gapMs <= 0) 1500f
            else minOf(1500f, gapMs / 2f)
        val total = if (gapMs <= 0) 13500L else gapMs + 1500L
        // v42: cruise velocity has a floor of 0.16 scale/sec
        // (was 0.35 spread over the whole gap: on a 6 s line
        // only ~0.08/s after a fast entrance, which read as a
        // pause). Long lines simply grow larger before exit.
        val spanSec = ((gapMs - fadeIn) / 1000f).coerceAtLeast(0.1f)
        val cruiseVel = if (gapMs <= 0) 0.05f else
            maxOf(0.16f, 0.35f / spanSec)
                .coerceAtMost(1.4f / spanSec)
        dashCruiseVel = cruiseVel
        val cruiseEnd = 1f + cruiseVel * spanSec
        // Entrance cubic whose end derivative equals cruiseVel,
        // so velocity is continuous entrance -> cruise -> exit
        // and never approaches zero mid-line.
        val k = cruiseVel * (fadeIn / 1000f) / 0.7f // e'(1)
        val eB = -0.6f - k
        val eC = k - 0.2f
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = total
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { va ->
                centerDashPivots()
                val elapsed = (va.animatedValue as Float) * total
                when {
                    elapsed < fadeIn -> {
                        val f = elapsed / fadeIn
                        val e = 1.8f * f + eB * f * f + eC * f * f * f
                        val sc = 0.3f + 0.7f * e
                        karaCurrent.scaleX = sc; karaCurrent.scaleY = sc
                        karaCurrent.alpha = f
                        karaCurrent.translationY = 0f
                    }
                    gapMs <= 0 -> {
                        // title: steady push-in at 0.05/s
                        val sc = 1f + cruiseVel *
                            ((elapsed - fadeIn) / 1000f)
                        karaCurrent.scaleX = sc; karaCurrent.scaleY = sc
                        karaCurrent.alpha = 1f
                        karaCurrent.translationY = 0f
                    }
                    elapsed < gapMs -> {
                        // cruise: constant velocity, never pauses
                        val sc = 1f + cruiseVel *
                            ((elapsed - fadeIn) / 1000f)
                        karaCurrent.scaleX = sc; karaCurrent.scaleY = sc
                        karaCurrent.alpha = 1f
                        karaCurrent.translationY = 0f
                    }
                    else -> {
                        val f = ((elapsed - gapMs) / 1500f)
                            .coerceIn(0f, 1f)
                        val delta = (2.9f - cruiseEnd)
                            .coerceAtLeast(0.2f)
                        val p = (cruiseVel * 1.5f / delta)
                            .coerceIn(0.15f, 0.65f)
                        val e = p * f + (1f - p) * f * f * f
                        val sc = cruiseEnd + delta * e
                        karaCurrent.scaleX = sc; karaCurrent.scaleY = sc
                        karaCurrent.alpha =
                            1f - Math.pow(f.toDouble(), 1.4).toFloat()
                        karaCurrent.translationY = 0f
                    }
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    if (dashAnimator === this@apply) {
                        dashAnimator = null
                        if (gapMs <= 0) resetStarTextMotion()
                    }
                }
                override fun onAnimationCancel(a: android.animation.Animator) {
                    if (dashAnimator === this@apply) dashAnimator = null
                }
            })
        }
        dashAnimator = anim
        anim.start()
    }

    /**
     * Motion-graphics entrance for the current line. Six variants
     * cycle deterministically by [seed] (line index), so consecutive
     * lines feel like alternating templates:
     * 0 slide + mask reveal, 1 scale pop overshoot,
     * 2 letter-spacing expand, 3 per-char stagger rise,
     * 4 skew slide, 5 drop + rotation settle.
     * Prev/next stay faint and drift in slightly delayed.
     */
    private fun animateStarEntrance(seed: Int, durationMs: Long) {
        resetStarTextMotion()
        val variant = ((seed % 6) + 6) % 6
        val plain = karaCurrent.text.toString()
        var spans: List<RiseSpan>? = null
        if (variant == 3 && plain.length in 2..40) {
            val ss = SpannableString(plain)
            val list = ArrayList<RiseSpan>()
            for (i in plain.indices) {
                val sp = RiseSpan().apply { alpha = 0; dy = dp(26) }
                ss.setSpan(sp, i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                list.add(sp)
            }
            spans = list
            karaCurrent.text = ss
        }
        karaPrev.alpha = 0.25f; karaPrev.translationY = dp(10).toFloat()
        karaNext.alpha = 0.25f; karaNext.translationY = dp(10).toFloat()
        val w = karaCurrent.width
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                // prev/next: delayed faint drift-in (never full alpha
                // jump; their base colors are already dim)
                val pf = ((f - 0.25f) / 0.75f).coerceIn(0f, 1f)
                karaPrev.alpha = 0.25f + 0.75f * pf
                karaNext.alpha = 0.25f + 0.75f * pf
                karaPrev.translationY = dp(10) * (1f - pf)
                karaNext.translationY = dp(10) * (1f - pf)
                when (variant) {
                    0 -> { // slide + mask reveal L->R
                        karaCurrent.alpha = 1f
                        karaCurrent.translationX = -dp(46) * (1f - f)
                        if (w > 0) karaCurrent.clipBounds =
                            Rect(0, 0, (w * (0.08f + 0.92f * f)).toInt(),
                                karaCurrent.height)
                    }
                    1 -> { // scale pop with overshoot
                        val o = OvershootInterpolator(2.4f)
                            .getInterpolation(f)
                        val sc = 0.68f + 0.32f * o
                        karaCurrent.scaleX = sc; karaCurrent.scaleY = sc
                        karaCurrent.alpha = (f * 2.2f).coerceAtMost(1f)
                    }
                    2 -> { // letter-spacing expand -> settle
                        karaCurrent.letterSpacing = 0.42f * (1f - f)
                        karaCurrent.alpha = (f * 1.8f).coerceAtMost(1f)
                        karaCurrent.translationY = dp(14) * (1f - f)
                    }
                    3 -> { // per-char stagger rise
                        karaCurrent.alpha = 1f
                        val sp = spans
                        if (sp != null) {
                            val n = sp.size
                            for (i in sp.indices) {
                                val cf = ((f * (n + 4) - i) / 4f)
                                    .coerceIn(0f, 1f)
                                val e = 1f - (1f - cf) * (1f - cf)
                                sp[i].alpha = (255 * e).toInt()
                                sp[i].dy = (dp(26) * (1f - e)).toInt()
                            }
                            karaCurrent.invalidate()
                        } else {
                            karaCurrent.alpha = f
                            karaCurrent.translationY = dp(20) * (1f - f)
                        }
                    }
                    4 -> { // skew slide
                        karaCurrent.paint.textSkewX = -0.38f * (1f - f)
                        karaCurrent.translationX = dp(72) * (1f - f)
                        karaCurrent.alpha = (f * 2f).coerceAtMost(1f)
                        karaCurrent.invalidate()
                    }
                    else -> { // drop + rotation settle
                        val o = OvershootInterpolator(1.8f)
                            .getInterpolation(f)
                        karaCurrent.translationY = -dp(54) * (1f - o)
                        karaCurrent.rotation = -3.2f * (1f - o)
                        karaCurrent.alpha = (f * 2.2f).coerceAtMost(1f)
                    }
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    // settle to exact final state (also strips spans)
                    if (starAnimator === this@apply) resetStarTextMotion()
                }
                override fun onAnimationCancel(a: android.animation.Animator) {
                    if (starAnimator === this@apply) {
                        starAnimator = null
                    }
                }
            })
        }
        starAnimator = anim
        anim.start()
    }

    /**
     * Effects (and PCM analysis) run ONLY while all of these hold:
     * karaoke screen visible, activity resumed
     * (screen on + foreground), and music playing. Screen off /
     * background / paused / karaoke hidden => analysis off, rendering
     * stopped, effect state cleared. Audio playback is unaffected.
     */
    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    /** Amplitude capture (Visualizer) needs RECORD_AUDIO. It is only
     *  requested when the user actually opens karaoke with an effect
     *  on; denying it just leaves effects still, playback unaffected. */
    private fun requestRecordPermissionIfNeeded() {
        if (!hasRecordPermission()) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.RECORD_AUDIO), 2
            )
        }
    }

    private fun updateEffectsActive() {
        val karaokePlaying = ::karaokeScreen.isInitialized &&
            karaokeScreen.visibility == View.VISIBLE &&
            activityResumed &&
            controller?.isPlaying == true
        val active = hasRecordPermission() && karaokePlaying
        AmplitudeBus.mode = effectTemplate
        AmplitudeBus.active = active
        handler.removeCallbacks(effectRunnable)
        if (active) {
            handler.post(effectRunnable)
        } else if (::karaEffectView.isInitialized) {
            karaEffectView.clear()
            if (::karaCurrent.isInitialized)
                karaCurrent.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            resetStarTextMotion()
            karaCurrent.scaleX = 1f
            karaCurrent.scaleY = 1f
            karaCurrent.translationX = 0f
            karaCurrent.translationY = 0f
            karaCurrent.rotation = 0f
        }
        // v44: dash title breathing is plain text motion, no
        // mic needed: run it whenever karaoke is up and
        // playing (pause settles at 2.0 via the reset above,
        // play resumes the loop here)
        if (dashTitleMode && karaokePlaying &&
            dashAnimator?.isRunning != true
        ) startDashTitleBreathing()
    }

    private val effectRunnable = object : Runnable {
        override fun run() {
            if (!AmplitudeBus.active) return
            effectFrame()
            handler.postDelayed(this, 33) // ~30 fps
        }

        private fun effectFrame() {
            if (effectTemplate == FxTemplate.STARLIGHT) {
                // v32: lyric text bounds for sparkles around the
                // line. karaColumn and the effect view both fill
                // the karaoke screen at 0,0, so karaCurrent's
                // left/top are already in effect-view coords;
                // text is centered, so inset by measured width.
                val tw = karaCurrent.paint.measureText(
                    karaCurrent.text?.toString() ?: "")
                    .coerceAtMost(karaCurrent.width.toFloat())
                val cx = karaCurrent.left + karaCurrent.width / 2f +
                    karaCurrent.translationX
                val top = karaCurrent.top + karaCurrent.paddingTop +
                    karaCurrent.translationY
                val bottom = karaCurrent.bottom - karaCurrent.paddingBottom +
                    karaCurrent.translationY
                karaEffectView.lyricBounds = android.graphics.RectF(
                    cx - tw / 2f, top, cx + tw / 2f, bottom)
            }
            karaEffectView.tick()
            val a = karaEffectView.smoothedAmp
            val t = System.currentTimeMillis() / 1000.0
            if (effectTemplate != FxTemplate.STARLIGHT &&
                effectTemplate != FxTemplate.DASH)
                karaCurrent.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            when (effectTemplate) {
                FxTemplate.GLOW -> {
                    // v11: gentle swaying only — slow smooth side-to-
                    // side drift + slight rotation, like floating.
                    // No jitter/vibration, no scaling pulse. Amplitude
                    // only gently widens the sway; it stays calm.
                    val sway = 0.45f + 0.55f * a
                    karaCurrent.scaleX = 1f
                    karaCurrent.scaleY = 1f
                    karaCurrent.translationX =
                        (kotlin.math.sin(t * 0.9) * dp(7) * sway).toFloat()
                    karaCurrent.translationY =
                        (kotlin.math.sin(t * 0.65 + 1.3) * dp(4) * sway).toFloat()
                    karaCurrent.rotation =
                        (kotlin.math.sin(t * 0.8 + 0.5) * 1.1 * sway).toFloat()
                }
                FxTemplate.RIPPLE -> {
                    // v12: ripple text back to the previous lively
                    // jitter + scale pulse (distinct from glow's
                    // gentle sway). Fast small vibration following
                    // amplitude; fixed size, long lines wrap (v37).
                    // v14: jitter offsets halved per user (scale pulse
                    // unchanged).
                    val s = 1f + 0.09f * a
                    karaCurrent.scaleX = s
                    karaCurrent.scaleY = s
                    karaCurrent.translationX =
                        (kotlin.math.sin(t * 31.0) * dp(3) * 0.5f * a).toFloat()
                    karaCurrent.translationY =
                        (kotlin.math.cos(t * 37.0) * dp(3) * 0.5f * a -
                            dp(2) * 0.5f * a).toFloat()
                    karaCurrent.rotation =
                        (kotlin.math.sin(t * 23.0) * 0.4 * a).toFloat()
                }
                FxTemplate.STARLIGHT -> {
                    // v32 lyric glow: subtle edge halo only
                    // (v30's was far too strong) — small radius,
                    // low alpha, slight loudness scaling. The
                    // sparkle glints around the line (effect view)
                    // carry the loud-part excitement instead.
                    val gl = karaEffectView.starLevelValue
                    if (gl <= 0.01f) {
                        karaCurrent.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                    } else {
                        val alpha = (28 + 72 * gl).toInt().coerceIn(0, 255)
                        val glowColor = Color.argb(alpha, Color.red(karaColor),
                            Color.green(karaColor), Color.blue(karaColor))
                        karaCurrent.setShadowLayer(dp(2) + dp(5) * gl, 0f, 0f, glowColor)
                    }
                    // entrance animator owns the transform while it
                    // runs; afterwards only a barely-there float
                    if (starAnimator?.isRunning != true) {
                        karaCurrent.scaleX = 1f
                        karaCurrent.scaleY = 1f
                        karaCurrent.translationX = 0f
                        karaCurrent.translationY =
                            (kotlin.math.sin(t * 0.8) * dp(2)).toFloat()
                        karaCurrent.rotation = 0f
                    }
                }
                FxTemplate.DASH -> {
                    // dashAnimator owns scale/alpha/translationY
                    karaCurrent.translationX = 0f
                    karaCurrent.rotation = 0f
                    // v39 overall glow: louder = text (and ghost)
                    // more dazzling — wider/brighter halo and a
                    // white-hot core color at high level
                    val dl = karaEffectView.dashLevelValue
                    fun mixWhite(c: Int, f: Float) =
                        (c + (255 - c) * f).toInt().coerceIn(0, 255)
                    val wf = dl * 0.50f
                    val hot = Color.rgb(
                        mixWhite(Color.red(karaColor), wf),
                        mixWhite(Color.green(karaColor), wf),
                        mixWhite(Color.blue(karaColor), wf))
                    val glowAlpha = (60 + 195 * dl).toInt().coerceIn(0, 255)
                    val glowColor = Color.argb(glowAlpha,
                        mixWhite(Color.red(karaColor), dl * 0.35f),
                        mixWhite(Color.green(karaColor), dl * 0.35f),
                        mixWhite(Color.blue(karaColor), dl * 0.35f))
                    val radius = dp(3) + dp(27) * dl
                    karaCurrent.setTextColor(hot)
                    karaCurrent.setShadowLayer(radius, 0f, 0f, glowColor)
                    if (::karaDashGhost.isInitialized &&
                        karaDashGhost.visibility == View.VISIBLE) {
                        karaDashGhost.setTextColor(hot)
                        karaDashGhost.setShadowLayer(radius, 0f, 0f, glowColor)
                    }
                    if (dashAnimator?.isRunning != true &&
                        karaCurrent.alpha > 0.05f) {
                        karaCurrent.scaleX = 1f; karaCurrent.scaleY = 1f
                        karaCurrent.translationY = 0f
                    }
                }
                else -> {
                    karaCurrent.scaleX = 1f
                    karaCurrent.scaleY = 1f
                    karaCurrent.translationX = 0f
                    karaCurrent.translationY = 0f
                    karaCurrent.rotation = 0f
                }
            }
        }
    }

    /** Long-press track change: hold shows a rotating ring that
     *  fills over 2 s; past 2 s, right half = next, left = previous.
     *  Releasing early cancels and does NOT toggle pause. */
    private val karaHoldRunnable = object : Runnable {
        override fun run() {
            if (!karaHoldActive) return
            val held = System.currentTimeMillis() - karaDownMs
            if (held >= 2000) {
                karaHoldTriggered = true
                cancelKaraHold()
                val next = karaDownX >= karaokeScreen.width / 2
                if (next) seekNext()
                else controller?.seekToPreviousMediaItem()
                karaSkip.text = if (next) "⏭" else "⏮"
                karaSkip.visibility = View.VISIBLE
                karaSkip.alpha = 0.9f
                karaSkip.animate().cancel()
                karaSkip.animate().alpha(0f).setDuration(450)
                    .withEndAction { karaSkip.visibility = View.GONE }.start()
                return
            }
            // ring appears after a short press so plain taps stay clean
            if (held > 220) {
                karaHoldRing.visibility = View.VISIBLE
                karaHoldRing.progress = held / 2000f
                karaHoldRing.invalidate()
            }
            handler.postDelayed(this, 33)
        }
    }

    private fun startKaraHold(x: Float, y: Float) {
        karaDownMs = System.currentTimeMillis()
        karaDownX = x
        karaHoldTriggered = false
        karaHoldActive = true
        karaHoldRing.centerX = x
        karaHoldRing.centerY = y
        karaHoldRing.ringColor = karaColor
        karaHoldRing.progress = 0f
        handler.removeCallbacks(karaHoldRunnable)
        handler.post(karaHoldRunnable)
    }

    private fun cancelKaraHold() {
        karaHoldActive = false
        handler.removeCallbacks(karaHoldRunnable)
        if (::karaHoldRing.isInitialized) {
            karaHoldRing.progress = 0f
            karaHoldRing.visibility = View.GONE
        }
    }

    /** Karaoke touch: short tap toggles pause/resume immediately,
     *  long-press (>2 s, ring) left/right half = prev/next track,
     *  vertical drag scrubs lyric lines (release seeks and plays). */
    private fun onKaraokeTouch(ev: MotionEvent): Boolean {
        val rowH = dp(72).toFloat()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                karaTouchDownY = ev.y
                karaScrubbing = false
                startKaraHold(ev.x, ev.y)
                if (lyricLines.isNotEmpty() && !lyricsOffForCurrent()) {
                    karaScrubStartIndex =
                        karaCurrentIndex.coerceIn(0, lyricLines.lastIndex)
                    karaScrubFocusIndex = karaScrubStartIndex
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = ev.y - karaTouchDownY
                if (lyricLines.isNotEmpty() && !lyricsOffForCurrent() && !karaScrubbing &&
                    kotlin.math.abs(dy) > dp(14)
                ) {
                    karaScrubbing = true
                    cancelKaraHold()
                    karaColumn.animate().cancel()
                    karaColumn.visibility = View.GONE
                    if (::karaDashGhost.isInitialized)
                        karaDashGhost.visibility = View.GONE
                    karaScrubList.visibility = View.VISIBLE
                    karaScrubTime.visibility = View.VISIBLE
                }
                if (karaScrubbing) {
                    // drag up -> later lines, drag down -> earlier lines
                    val floatIdx = karaScrubStartIndex + (-dy / rowH)
                    karaScrubFocusIndex = kotlin.math.round(floatIdx).toInt()
                        .coerceIn(0, lyricLines.lastIndex)
                    val frac = (floatIdx - karaScrubFocusIndex)
                        .coerceIn(-0.5f, 0.5f)
                    karaScrubList.translationY = -frac * rowH
                    updateKaraScrubRows()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val heldMs = System.currentTimeMillis() - karaDownMs
                val wasTriggered = karaHoldTriggered
                cancelKaraHold()
                if (karaScrubbing) {
                    karaScrubbing = false
                    karaScrubList.visibility = View.GONE
                    karaScrubList.translationY = 0f
                    karaScrubTime.visibility = View.GONE
                    karaColumn.visibility = View.VISIBLE
                    if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        val line = lyricLines[karaScrubFocusIndex]
                        val c = controller
                        if (c != null) {
                            val dur = if (c.duration > 0) c.duration else npSeek.max.toLong()
                            // v17: glow displays 200ms early, so seek
                            // 200ms before the line to match what's shown.
                            // v28: starlight displays 1s early, same idea.
                            val earlyMs = when (effectTemplate) {
                                FxTemplate.GLOW -> 200L
                                FxTemplate.STARLIGHT -> 1000L
                                FxTemplate.DASH -> 1500L
                                else -> 0L
                            }
                            val lineMs = (line.timeMs - earlyMs).coerceAtLeast(0)
                            // invert the compressed-timeline scaling used
                            // in refreshLyricDisplay
                            val target = if (dur > 0 && lyricLastMs > dur)
                                lineMs * dur / lyricLastMs else lineMs
                            c.seekTo(target.coerceAtLeast(0))
                            c.play()
                            karaDisplayedIndex = Int.MIN_VALUE
                            refreshLyricDisplay(target, dur)
                        }
                    } else {
                        karaDisplayedIndex = Int.MIN_VALUE
                        refreshLyricDisplay()
                    }
                } else if (ev.actionMasked == MotionEvent.ACTION_UP &&
                    !wasTriggered && heldMs < 400
                ) {
                    // short tap: pause/resume immediately, no delay.
                    // A 0.4-2 s press released early does nothing.
                    togglePlay()
                }
            }
        }
        return true
    }

    private fun updateKaraScrubRows() {
        for ((i, row) in karaScrubRows.withIndex()) {
            val line = lyricLines.getOrNull(karaScrubFocusIndex + i - 3)
            row.text = when {
                line == null -> ""
                line.text.isEmpty() -> "♪"
                else -> line.text
            }
        }
        karaScrubTime.text = fmtTime(lyricLines[karaScrubFocusIndex].timeMs)
    }

    // ---------- list / folders ----------

    private inner class RowAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var rows: List<Row> = emptyList()

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val tv = TextView(parent.context).apply {
                setPadding(dp(12), dp(16), dp(12), dp(16))
                textSize = 19f
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            return object : RecyclerView.ViewHolder(tv) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val tv = holder.itemView as TextView
            when (val row = rows[position]) {
                is Row.Folder -> {
                    tv.text = if (row.name.contains('\n'))
                        "📁 ${row.name.substringBefore('\n')}   (${row.count})\n${row.name.substringAfter('\n')}"
                    else "📁 ${row.name}   (${row.count})"
                    tv.setTextColor(accent)
                    tv.setOnClickListener {
                        // jump to folder: clear any active search first
                        searchQuery = ""
                        if (::searchBox.isInitialized) searchBox.setText("")
                        currentPath = row.path
                        refreshList()
                    }
                }
                is Row.SongRow -> {
                    val s = row.song
                    tv.text = if (s.artist.isNotBlank() && s.artist != "<unknown>")
                        "${s.title}\n${s.artist} · ${fmtTime(s.durationMs)}"
                    else "${s.title}\n${fmtTime(s.durationMs)}"
                    tv.setTextColor(Color.WHITE)
                    tv.setOnClickListener { playSong(s) }
                }
            }
        }
    }

    private fun refreshList() {
        shuffleRow.visibility =
            if (currentPath.isEmpty() && searchQuery.isEmpty()) View.VISIBLE else View.GONE
        val rows = ArrayList<Row>()
        if (searchQuery.isNotEmpty()) {
            val q = searchQuery.lowercase()
            // v23: folder-name matches first (distinct 📁 rows),
            // then song matches unchanged
            val folderCounts = LinkedHashMap<String, Int>()
            for (s in songs) {
                if (s.folder.isEmpty()) continue
                folderCounts[s.folder] = (folderCounts[s.folder] ?: 0) + 1
            }
            // also match parent folders of nested paths
            val allFolders = LinkedHashMap<String, Int>()
            for ((folder, _) in folderCounts) {
                var p = folder
                while (p.isNotEmpty()) {
                    if (p !in allFolders)
                        allFolders[p] = songs.count { it.folder.startsWith(p) }
                    val trimmed = p.trimEnd('/')
                    p = if (trimmed.contains('/'))
                        trimmed.substringBeforeLast('/') + "/" else ""
                }
            }
            val folderHits = allFolders.entries
                .filter { (path, _) ->
                    path.trimEnd('/').substringAfterLast('/')
                        .lowercase().contains(q)
                }
                .sortedBy { it.key }
            for ((path, count) in folderHits) {
                val name = path.trimEnd('/').substringAfterLast('/')
                rows.add(Row.Folder("$name\n$path", path, count))
            }
            val hits = songs.filter {
                it.title.lowercase().contains(q) || it.artist.lowercase().contains(q)
            }
            pathText.text =
                "搜尋「$searchQuery」：${folderHits.size} 個資料夾 · ${hits.size} 首"
            hits.take(2000).forEach { rows.add(Row.SongRow(it)) }
        } else {
            pathText.text = if (currentPath.isEmpty())
                "全部資料夾 · 共 ${songs.size} 首"
            else "📁 $currentPath"
            // child folders
            val childCounts = LinkedHashMap<String, Int>()
            for (s in songs) {
                if (!s.folder.startsWith(currentPath)) continue
                val rest = s.folder.removePrefix(currentPath)
                if (rest.isEmpty()) continue
                val seg = rest.substringBefore('/')
                if (seg.isNotEmpty()) childCounts[seg] = (childCounts[seg] ?: 0) + 1
            }
            for ((seg, count) in childCounts.toSortedMap()) {
                rows.add(Row.Folder(seg, currentPath + seg + "/", count))
            }
            // songs directly in this folder
            for (s in songs) {
                if (s.folder == currentPath) rows.add(Row.SongRow(s))
            }
        }
        adapter.rows = rows
        adapter.notifyDataSetChanged()
        listView.scrollToPosition(0)
    }

    override fun onBackPressed() {
        when {
            karaokeScreen.visibility == View.VISIBLE -> exitKaraokeToBrowse()
            playerScreen.visibility == View.VISIBLE -> showPlayer(false)
            searchQuery.isNotEmpty() -> { searchQuery = ""; refreshList() }
            currentPath.isNotEmpty() -> {
                val trimmed = currentPath.trimEnd('/')
                currentPath = if (trimmed.contains('/'))
                    trimmed.substringBeforeLast('/') + "/" else ""
                refreshList()
            }
            else -> super.onBackPressed()
        }
    }

    // ---------- playback ----------

    private fun connectController() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        controllerFuture?.addListener({
            controller = controllerFuture?.get()
            controller?.addListener(object : Player.Listener {
                override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                    onSongChanged(item)
                }
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    updatePlayButtons(isPlaying)
                    if (!isPlaying) savePlaybackState()
                }
                override fun onPlaybackStateChanged(state: Int) {
                    // last song of a shuffle round finished: auto-start
                    // the next round, reshuffled (v11)
                    // shuffle round end -> reshuffled next round;
                    // folder sequential end -> loop from first (v20)
                    // v49: FOLDER end is handled in PlaybackService
                    // (activity may be destroyed/recreated while the
                    // service keeps playing, losing queueKind here).
                    if (state == Player.STATE_ENDED &&
                        queueKind == QueueKind.SHUFFLE_ALL
                    ) startNextRound()
                }
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    Toast.makeText(
                        this@MainActivity,
                        "播放錯誤 ${error.errorCodeName} (${error.errorCode})",
                        Toast.LENGTH_LONG
                    ).show()
                }
            })
            rehydrateQueueFromSavedIfPlaying()
            updatePlayButtons(controller?.isPlaying == true)
            updateModeButtons()
            onSongChanged(controller?.currentMediaItem)
            if (startupOpenKaraoke && controller?.currentMediaItem != null) {
                startupOpenKaraoke = false
                pendingRestore = false
                enterKaraoke()
            }
            if (controller?.currentMediaItem == null) {
                syncMiniBar() // shows 繼續播放 bar if a saved state exists
                if (pendingRestore && songs.isNotEmpty()) {
                    pendingRestore = false
                    restoreSavedPlayback(pendingRestoreKaraoke, pendingRestoreAutoplay)
                }
            }
        }, MoreExecutors.directExecutor())
    }

    private fun mediaItemOf(s: Song): MediaItem =
        MediaItem.Builder()
            .setMediaId(s.id.toString())
            .setUri(s.uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(s.title).setArtist(s.artist).setAlbumTitle(s.album)
                    .build()
            )
            .build()

    /** Shuffle avoiding [avoidId] as the first song when possible, so
     *  a new round / reshuffle doesn't immediately repeat the song
     *  that just played. */
    private fun shuffledAvoidingFirst(list: List<Song>, avoidId: Long?): List<Song> {
        val order = list.shuffled().toMutableList()
        if (order.size > 1 && avoidId != null && order[0].id == avoidId) {
            val swap = 1 + (Math.random() * (order.size - 1)).toInt()
            val tmp = order[0]; order[0] = order[swap]; order[swap] = tmp
        }
        return order
    }

    /** Queue every song in the library, shuffled, and start playing. */
    private fun playAllShuffled() = startShuffleAllRound(reshuffle = false, openKaraoke = true)

    /** 「重新洗牌」on the main screen: fresh shuffle of everything. */
    private fun reshuffleAll() = startShuffleAllRound(reshuffle = true, openKaraoke = true)

    private fun startShuffleAllRound(reshuffle: Boolean, openKaraoke: Boolean = false) {
        val c = controller ?: run {
            Toast.makeText(this, "播放器尚未就緒", Toast.LENGTH_SHORT).show(); return
        }
        if (songs.isEmpty()) {
            Toast.makeText(this, "還沒有歌曲", Toast.LENGTH_SHORT).show(); return
        }
        // Shuffle lightweight refs only; feed MediaItems in chunks.
        val currentId = c.currentMediaItem?.mediaId?.toLongOrNull()
        shuffleAllOrder = shuffledAvoidingFirst(songs, currentId)
        shuffleAllNext = 0
        shuffleAllBaseIndex = 0
        queueKind = QueueKind.SHUFFLE_ALL
        val firstChunk = nextShuffleChunk(SHUFFLE_CHUNK)
        c.shuffleModeEnabled = false
        c.repeatMode = Player.REPEAT_MODE_OFF
        updateModeButtons()
        c.setMediaItems(firstChunk, 0, 0)
        c.prepare()
        c.play()
        savePlaybackState(forceQueue = true)
        miniBar.visibility = View.VISIBLE
        if (openKaraoke) enterKaraoke() // auto next-round keeps current screen
        Toast.makeText(
            this,
            if (reshuffle) "重新洗牌：全部 ${songs.size} 首"
            else "全部 ${songs.size} 首隨機播放",
            Toast.LENGTH_SHORT
        ).show()
    }

    /** Start a fresh shuffled round of the current folder queue. */
    private fun startFolderRound() {
        val c = controller ?: return
        if (folderQueueSongs.isEmpty()) return
        val currentId = c.currentMediaItem?.mediaId?.toLongOrNull()
        val order = shuffledAvoidingFirst(folderQueueSongs, currentId)
        c.shuffleModeEnabled = false
        c.repeatMode = Player.REPEAT_MODE_OFF
        updateModeButtons()
        c.setMediaItems(order.map { mediaItemOf(it) }, 0, 0)
        c.prepare()
        c.play()
        savePlaybackState(forceQueue = true)
        miniBar.visibility = View.VISIBLE
    }

    /** 資料夾順播 loop (v20): last song finished / next pressed on
     *  last -> restart the folder queue from its first song. */
    private fun startFolderSequentialLoop() {
        val c = controller ?: return
        if (folderQueueSongs.isEmpty()) return
        c.shuffleModeEnabled = false
        c.repeatMode = Player.REPEAT_MODE_OFF
        updateModeButtons()
        c.setMediaItems(folderQueueSongs.map { mediaItemOf(it) }, 0, 0)
        c.prepare()
        c.play()
        savePlaybackState(forceQueue = true)
        miniBar.visibility = View.VISIBLE
    }

    /** Album cover on the settings page (v20): embedded art first,
     *  then web search, cached locally (see Cover.kt). */
    private fun loadCover(song: Song) {
        coverSongId = song.id
        npCover.setImageDrawable(null)
        npCover.visibility = View.GONE
        npCoverPlaceholder.visibility = View.VISIBLE
        io.execute {
            val bmp = try { Cover.load(this, song) } catch (_: Exception) { null }
            handler.post {
                if (coverSongId == song.id && bmp != null) {
                    npCover.setImageBitmap(bmp)
                    npCover.visibility = View.VISIBLE
                    npCoverPlaceholder.visibility = View.GONE
                }
                refreshCacheSize()
            }
        }
    }

    private fun refreshCacheSize() {
        if (!::cacheSizeText.isInitialized) return
        io.execute {
            val bytes = Cover.cacheBytes(this) + db.lyricsCacheBytes()
            val label = when {
                bytes >= 1024L * 1024 -> "快取約 ${bytes / (1024 * 1024)} MB"
                bytes >= 1024 -> "快取約 ${bytes / 1024} KB"
                else -> "快取約 $bytes B"
            }
            handler.post { cacheSizeText.text = label }
        }
    }

    /** Clear lyrics + cover caches only; settings, song index and
     *  resume state are kept. */
    private fun confirmClearCache() {
        AlertDialog.Builder(this)
            .setTitle("清除快取")
            .setMessage("清除歌詞與封面快取？設定、歌曲索引與續播紀錄不受影響，之後播放會重新查詢。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清除") { _, _ ->
                io.execute {
                    db.clearLyrics()
                    Cover.clear(this)
                    handler.post {
                        Toast.makeText(this, "快取已清除", Toast.LENGTH_SHORT).show()
                        refreshCacheSize()
                    }
                }
            }
            .show()
    }

    /** True when the current song is the last of a shuffle round. */
    private fun isAtRoundEnd(): Boolean {
        val c = controller ?: return false
        if (c.mediaItemCount == 0) return false
        val atLastItem = c.currentMediaItemIndex >= c.mediaItemCount - 1
        return when (queueKind) {
            QueueKind.SHUFFLE_ALL ->
                atLastItem && shuffleAllNext >= shuffleAllOrder.size
            QueueKind.FOLDER -> atLastItem
            QueueKind.NONE -> false
        }
    }

    /** Auto-start the next shuffle round. Returns true if handled. */
    private fun startNextRound(): Boolean {
        return when (queueKind) {
            QueueKind.SHUFFLE_ALL -> {
                if (songs.isEmpty()) false
                else { startShuffleAllRound(reshuffle = true); true }
            }
            QueueKind.FOLDER -> {
                if (folderQueueSongs.isEmpty()) false
                else if (folderShuffle) { startFolderRound(); true }
                else { startFolderSequentialLoop(); true }
            }
            QueueKind.NONE -> false
        }
    }

    /** Next-track entry point for all in-app buttons/gestures: on the
     *  last song of a shuffle round, start the next round instead. */
    private fun seekNext() {
        val c = controller ?: return
        if (c.currentMediaItem == null && loadSavedPlayback() != null) {
            // mini-bar next before restore: restore paused, step to
            // the next song, stay paused
            if (restoreSavedPlayback(openKaraoke = false, autoplay = false)) {
                if (!(isAtRoundEnd() && startNextRound()))
                    c.seekToNextMediaItem()
                c.pause()
                savePlaybackState()
            }
            return
        }
        if (isAtRoundEnd() && startNextRound()) return
        c.seekToNextMediaItem()
    }

    /** Toggle 資料夾隨機 / 資料夾順播. If a folder queue is playing,
     *  rebuild the upcoming queue in place without interrupting the
     *  current song: ON = remaining songs shuffled, OFF = remaining
     *  songs in folder order after the current one. */
    private fun toggleFolderShuffle() {
        folderShuffle = !folderShuffle
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putBoolean("folder_shuffle", folderShuffle).apply()
        updateModeButtons()
        val c = controller ?: return
        if (queueKind != QueueKind.FOLDER || folderQueueSongs.isEmpty()) return
        val currentId = c.currentMediaItem?.mediaId?.toLongOrNull() ?: return
        if (folderQueueSongs.none { it.id == currentId }) return
        val idx = c.currentMediaItemIndex
        val upcoming = if (folderShuffle) {
            folderQueueSongs.filter { it.id != currentId }.shuffled()
        } else {
            val pos = folderQueueSongs.indexOfFirst { it.id == currentId }
            folderQueueSongs.drop(pos + 1)
        }
        if (idx + 1 < c.mediaItemCount) c.removeMediaItems(idx + 1, c.mediaItemCount)
        if (upcoming.isNotEmpty()) c.addMediaItems(upcoming.map { mediaItemOf(it) })
        c.shuffleModeEnabled = false
        c.repeatMode = Player.REPEAT_MODE_OFF
        savePlaybackState(forceQueue = true)
    }

    private fun nextShuffleChunk(size: Int): List<MediaItem> {
        val end = minOf(shuffleAllNext + size, shuffleAllOrder.size)
        if (shuffleAllNext >= end) return emptyList()
        val chunk = shuffleAllOrder.subList(shuffleAllNext, end).map { mediaItemOf(it) }
        shuffleAllNext = end
        return chunk
    }

    /** Top up the player queue from the shuffled-all order when running low. */
    private fun topUpShuffleQueue() {
        val c = controller ?: return
        if (shuffleAllNext >= shuffleAllOrder.size) return
        val remaining = c.mediaItemCount - c.currentMediaItemIndex
        if (remaining < SHUFFLE_CHUNK / 2) {
            val chunk = nextShuffleChunk(SHUFFLE_CHUNK)
            if (chunk.isNotEmpty()) {
                c.addMediaItems(chunk)
                savePlaybackState()
            }
        }
    }

    private fun playSong(song: Song) {
        val c = controller ?: run {
            Toast.makeText(this, "播放器尚未就緒", Toast.LENGTH_SHORT).show(); return
        }
        val queueSongs = if (searchQuery.isNotEmpty()) {
            val q = searchQuery.lowercase()
            songs.filter { it.title.lowercase().contains(q) || it.artist.lowercase().contains(q) }
                .take(2000)
        } else {
            songs.filter { it.folder == song.folder }
        }
        // leaving shuffle-all mode: folder/search queue takes over
        shuffleAllOrder = emptyList()
        shuffleAllNext = 0
        shuffleAllBaseIndex = 0
        queueKind = QueueKind.FOLDER
        folderQueueSongs = queueSongs
        // 資料夾隨機: tapped song first, rest shuffled (own order,
        // player shuffleMode stays OFF). 資料夾順播: folder order.
        val order: List<Song>
        val startIndex: Int
        if (folderShuffle) {
            order = listOf(song) +
                queueSongs.filter { it.id != song.id }.shuffled()
            startIndex = 0
        } else {
            order = queueSongs
            startIndex = queueSongs.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
        }
        c.shuffleModeEnabled = false
        c.repeatMode = Player.REPEAT_MODE_OFF
        updateModeButtons()
        c.setMediaItems(order.map { mediaItemOf(it) }, startIndex, 0)
        c.prepare()
        c.play()
        savePlaybackState(forceQueue = true)
        miniBar.visibility = View.VISIBLE
        enterKaraoke() // v12: tapping a song opens karaoke directly
    }

    private fun togglePlay() {
        val c = controller
        if (c?.currentMediaItem == null && loadSavedPlayback() != null) {
            // mini-bar play before restore: restore and play in place
            restoreSavedPlayback(
                openKaraoke = karaokeScreen.visibility == View.VISIBLE,
                autoplay = true
            )
            return
        }
        c?.let { if (it.isPlaying) it.pause() else it.play() }
    }

    private fun updatePlayButtons(playing: Boolean) {
        val label = if (playing) "⏸" else "▶"
        if (controller?.currentMediaItem != null) miniBar.visibility = View.VISIBLE
        miniPlayBtn.text = label
        npPlayBtn.text = label
        updateKaraokeKeepAwake(playing)
        updateEffectsActive()
    }

    /** Folder shuffle pill: ON 「資料夾隨機」 (accent pill),
     *  OFF 「資料夾順播」 (dark pill with outline). */
    private fun updateModeButtons() {
        if (!::npShuffleBtn.isInitialized) return
        npShuffleBtn.text = if (folderShuffle) "資料夾隨機" else "資料夾順播"
        npShuffleBtn.setTextColor(
            if (folderShuffle) Color.parseColor("#0B1520") else Color.WHITE
        )
        npShuffleBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(28).toFloat() // pill / 圓弧狀
            setColor(if (folderShuffle) accent else card)
            if (!folderShuffle) setStroke(dp(2), sub)
        }
    }

    /** Show/hide + refresh the mini player from the controller's current
     *  item. Uses media metadata as fallback so the bar appears even when
     *  the song index has not finished loading (e.g. returning to the app
     *  while music kept playing in the background). */
    private fun syncMiniBar() {
        val item = controller?.currentMediaItem
        if (item == null) {
            // v18: nothing loaded (app was closed) but a saved state
            // exists -> 繼續播放 bar; tap restores queue + position
            // into paused karaoke.
            val saved = loadSavedPlayback()
            if (saved == null) {
                miniBar.visibility = View.GONE
                return
            }
            miniBar.visibility = View.VISIBLE
            miniTitle.text = if (saved.artist.isNotBlank() && saved.artist != "<unknown>")
                "▶ 繼續播放 ♪ ${saved.title} — ${saved.artist}"
            else "▶ 繼續播放 ♪ ${saved.title}"
            miniPlayBtn.text = "▶"
            return
        }
        miniBar.visibility = View.VISIBLE
        val song = item.mediaId.toLongOrNull()?.let { songById[it] }
        val title = song?.title ?: item.mediaMetadata.title?.toString() ?: ""
        val artist = song?.artist ?: item.mediaMetadata.artist?.toString() ?: ""
        miniTitle.text = if (artist.isNotBlank() && artist != "<unknown>")
            "♪ $title — $artist" else "♪ $title"
        miniPlayBtn.text = if (controller?.isPlaying == true) "⏸" else "▶"
    }

    private fun onSongChanged(item: MediaItem?) {
        topUpShuffleQueue()
        syncMiniBar()
        if (item != null) savePlaybackState()
        val id = item?.mediaId?.toLongOrNull() ?: return
        val song = songById[id] ?: return
        npFolder.text = song.folder.trim('/').substringAfterLast('/')
        npTitle.text = song.title
        npArtist.text = song.artist
        updateLyricsButton()
        npSeek.max = song.durationMs.toInt().coerceAtLeast(1)
        loadLyrics(song)
        loadCover(song)
        if (::karaokeScreen.isInitialized &&
            karaokeScreen.visibility == View.VISIBLE
        ) showKaraokeTitleArtist()
    }

    private fun loadLyrics(song: Song) {
        lyricSongId = song.id
        lyricLines = emptyList()
        lyricLastMs = 0
        karaCurrentIndex = -1
        karaDisplayedIndex = Int.MIN_VALUE
        npLyric.text = "歌詞載入中…"
        io.execute {
            val key = Lyrics.key(song)
            var lrc = db.getLyrics(key)
            if (lrc == null) {
                lrc = Lyrics.fetch(song)
                if (lrc != null) db.putLyrics(key, lrc)
            }
            val lines = if (lrc.isNullOrEmpty()) emptyList() else Lyrics.parse(lrc)
            handler.post {
                if (lyricSongId == song.id) {
                    lyricLines = lines
                    lyricLastMs = lines.lastOrNull()?.timeMs ?: 0
                    if (lyricsOffForCurrent()) {
                        npLyric.text = "歌詞已關閉"
                        if (karaokeScreen.visibility == View.VISIBLE)
                            showKaraokeTitleArtist()
                    } else if (lines.isEmpty()) {
                        npLyric.text = "無歌詞"
                        if (karaokeScreen.visibility == View.VISIBLE)
                            showKaraokeTitleArtist()
                    } else refreshLyricDisplay()
                }
            }
        }
    }

    /** Update now-playing lyric + karaoke prev/current/next for a position. */
    private fun refreshLyricDisplay(
        pos: Long = controller?.currentPosition ?: 0,
        dur: Long = controller?.duration?.takeIf { it > 0 } ?: npSeek.max.toLong()
    ) {
        // v21: lyrics turned off for this song -> title screen stays
        if (lyricLines.isEmpty() || lyricsOffForCurrent()) return
        // v44: real lyric lines take over from the dash title
        // screen (three-line breathing) back to current-only
        dashTitleMode = false
        // If the file's timeline is compressed (player duration shorter
        // than the last lyric timestamp, seen with bad duration metadata),
        // scale position into lyric time. Otherwise trust position as-is.
        var lyricPos = if (dur > 0 && lyricLastMs > dur)
            (pos.toDouble() * lyricLastMs / dur).toLong()
                .coerceAtMost((pos * 3) / 2 + 1000)
        else pos
        // v17: glow template shows lyrics 200ms early (user request);
        // v28: starlight shows 1s early. Spectrum/ripple timing
        // unchanged. Only while karaoke is up.
        if (karaokeScreen.visibility == View.VISIBLE) {
            if (effectTemplate == FxTemplate.GLOW) lyricPos += 200
            else if (effectTemplate == FxTemplate.STARLIGHT) lyricPos += 1000
            else if (effectTemplate == FxTemplate.DASH) lyricPos += 1500
        }
        val idx = Lyrics.currentIndex(lyricLines, lyricPos)
        val current = if (idx >= 0) lyricLines[idx].text else ""
        if (current.isNotEmpty() && npLyric.text.toString() != current)
            npLyric.text = current
        karaCurrentIndex = idx
        if (karaokeScreen.visibility == View.VISIBLE && !karaScrubbing) {
            fun applyTexts() {
                karaPrev.textSize = 26f
                karaCurrent.textSize = karaCurrentTextSize()
                karaNext.textSize = 30f
                karaPrev.text = if (idx > 0) lyricLines[idx - 1].text else ""
                karaCurrent.text = when {
                    idx < 0 -> "♪"
                    current.isEmpty() -> "♪"
                    else -> current
                }
                karaNext.text = lyricLines.getOrNull(idx + 1)?.text ?: ""
            }
            if (karaDisplayedIndex != Int.MIN_VALUE && idx != karaDisplayedIndex) {
                val gapMs = lyricLines.getOrNull(idx + 1)
                    ?.let { it.timeMs - lyricLines.getOrNull(idx.coerceAtLeast(0))!!.timeMs }
                    ?: 2000L
                if (effectTemplate == FxTemplate.DASH) {
                    // v48: dust rushes x3 through the fade
                    // crossfade, back to normal by its end
                    karaEffectView.triggerDustBoost()
                    startDashGhost() // old line keeps flying out +1.5s
                    applyTexts()
                    karaColumn.animate().cancel()
                    karaColumn.alpha = 1f
                    karaColumn.translationY = 0f
                    animateDashLine(gapMs)
                } else if (effectTemplate == FxTemplate.STARLIGHT) {
                    // v27: motion-graphics entrance, variant cycles
                    // deterministically by line index. v28: lyrics
                    // shown 1s early and entrance 3x slower
                    // (280-720ms -> 840-2160ms); fast lines capped
                    // relative to their gap so text stays readable
                    // instead of still animating when the next line
                    // arrives.
                    applyTexts()
                    karaColumn.animate().cancel()
                    karaColumn.alpha = 1f
                    karaColumn.translationY = 0f
                    val durMs = (gapMs * 2).coerceIn(840L, 2160L)
                        .coerceAtMost(maxOf(840L, gapMs * 4 / 3))
                    animateStarEntrance(idx, durMs)
                } else if (effectTemplate == FxTemplate.GLOW) {
                    // v13: only glow uses fade out / fade in transition.
                    // Shorten when the next line comes quickly so the
                    // fade never lags behind the singing.
                    val halfMs = (gapMs / 6).coerceIn(70L, 170L)
                    karaColumn.animate().cancel()
                    karaColumn.animate().alpha(0f)
                        .setDuration(halfMs)
                        .setInterpolator(DecelerateInterpolator())
                        .withEndAction {
                            applyTexts()
                            karaColumn.animate().alpha(1f)
                                .setDuration(halfMs)
                                .setInterpolator(DecelerateInterpolator())
                                .start()
                        }
                        .start()
                } else {
                    // v13: spectrum/ripple back to pre-v11 transition:
                    // column slides up + fades in, current line scales
                    // slightly. Duration adapts to gap (110-360ms).
                    applyTexts()
                    val durMs = (gapMs / 3).coerceIn(110L, 360L)
                    karaColumn.animate().cancel()
                    karaColumn.alpha = 0f
                    karaColumn.translationY = 48f
                    karaColumn.animate().alpha(1f).translationY(0f)
                        .setDuration(durMs)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                    karaCurrent.animate().cancel()
                    karaCurrent.scaleX = 0.96f
                    karaCurrent.scaleY = 0.96f
                    karaCurrent.animate().scaleX(1f).scaleY(1f)
                        .setDuration(durMs)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
            } else {
                karaColumn.animate().cancel()
                karaColumn.alpha = 1f
                karaColumn.translationY = 0f
                applyTexts()
                applyDashVisibility()
                if (effectTemplate == FxTemplate.STARLIGHT &&
                    karaDisplayedIndex == Int.MIN_VALUE
                ) animateStarEntrance(idx, 1800L) // v28: 3x slower
                else if (effectTemplate == FxTemplate.DASH &&
                    karaDisplayedIndex == Int.MIN_VALUE
                ) animateDashLine(
                    lyricLines.getOrNull(idx + 1)?.let {
                        it.timeMs - lyricLines.getOrNull(idx.coerceAtLeast(0))!!.timeMs
                    } ?: 0L)
            }
            karaDisplayedIndex = idx
        }
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            val c = controller
            if (c != null && c.currentMediaItem != null) {
                val pos = c.currentPosition
                // Display/seek use the player's own duration when available,
                // not MediaStore metadata (which is wrong on some files).
                val dur = if (c.duration > 0) c.duration else npSeek.max.toLong()
                if (!seeking) {
                    npSeek.max = dur.toInt().coerceAtLeast(1)
                    npSeek.progress = pos.toInt()
                }
                npTime.text = "${fmtTime(pos)} / ${fmtTime(dur)}"
                refreshLyricDisplay(pos, dur)
                // v18: persist position every ~5 s while playing so
                // closing/killing the app loses at most a few seconds
                if (c.isPlaying && ++progressTickCount >= 10) {
                    progressTickCount = 0
                    savePlaybackState()
                }
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onStart() {
        super.onStart()
        handler.post(progressRunnable)
        syncMiniBar()
        updatePlayButtons(controller?.isPlaying == true)
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        updateEffectsActive()
    }

    override fun onPause() {
        savePlaybackState()
        // screen off / backgrounded: stop all effect work immediately,
        // audio keeps playing in the service
        activityResumed = false
        updateEffectsActive()
        super.onPause()
    }

    override fun onStop() {
        savePlaybackState()
        handler.removeCallbacks(progressRunnable)
        activityResumed = false
        updateEffectsActive()
        super.onStop()
    }

    override fun onDestroy() {
        savePlaybackState()
        QueueBus.onNextAtEnd = null // v49: don't capture dead activity
        AmplitudeBus.active = false
        handler.removeCallbacks(effectRunnable)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        io.shutdown()
        super.onDestroy()
    }

    // ---------- permissions & scanning ----------

    private fun requestPermissionsIfNeeded() {
        val needed = ArrayList<String>()
        val audioPerm = if (Build.VERSION.SDK_INT >= 33)
            Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(this, audioPerm) != PackageManager.PERMISSION_GRANTED)
            needed.add(audioPerm)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.POST_NOTIFICATIONS)

        if (needed.isEmpty()) startScan()
        else ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2) {
            updateEffectsActive()
            return
        }
        val audioGranted = permissions.indices.any { i ->
            (permissions[i] == Manifest.permission.READ_MEDIA_AUDIO ||
                permissions[i] == Manifest.permission.READ_EXTERNAL_STORAGE) &&
                grantResults.getOrNull(i) == PackageManager.PERMISSION_GRANTED
        }
        if (audioGranted) startScan()
        else {
            headerText.text = "需要音樂讀取權限"
            pathText.text = "請到系統設定允許「音樂和音訊」權限後重新開啟"
        }
    }

    private fun startScan() {
        // show cached index immediately, then diff-sync with MediaStore in background
        io.execute {
            val cached = db.loadSongs()
            if (cached.isNotEmpty()) {
                handler.post {
                    songs = cached
                    songById = cached.associateBy { it.id }
                    headerText.text = "Space Kara DAP · ${songs.size} 首"
                    refreshList()
                    rehydrateQueueFromSavedIfPlaying()
                    onSongChanged(controller?.currentMediaItem)
                    if (pendingRestore && controller?.currentMediaItem == null) {
                        pendingRestore = false
                        restoreSavedPlayback(pendingRestoreKaraoke, pendingRestoreAutoplay)
                    }
                }
            }
            val fresh = Scanner.scan(this)
            db.syncSongs(fresh)
            val sorted = fresh.sortedWith(compareBy({ it.folder }, { it.title }))
            handler.post {
                songs = sorted
                songById = sorted.associateBy { it.id }
                headerText.text = "Space Kara DAP · ${songs.size} 首"
                refreshList()
                rehydrateQueueFromSavedIfPlaying()
                onSongChanged(controller?.currentMediaItem)
                // v18: saved song deleted from phone -> clear resume
                // state instead of showing a dead 繼續播放 bar
                val saved = loadSavedPlayback()
                if (saved != null && songs.isNotEmpty() &&
                    controller?.currentMediaItem == null &&
                    songById[saved.currentId] == null
                ) {
                    clearSavedPlayback()
                    syncMiniBar()
                } else if (pendingRestore && songs.isNotEmpty() &&
                    controller?.currentMediaItem == null
                ) {
                    pendingRestore = false
                    restoreSavedPlayback(pendingRestoreKaraoke, pendingRestoreAutoplay)
                }
                if (songs.isEmpty())
                    pathText.text = "找不到 mp3/flac，請確認歌曲已在手機儲存空間"
            }
        }
    }


    // ---------- v18: resume last playback after app close ----------

    private fun queueIdsFile() = File(filesDir, "playback_queue.bin")
    private fun sourceIdsFile() = File(filesDir, "playback_source.bin")

    private fun writeIds(file: File, ids: List<Long>) {
        try {
            java.io.DataOutputStream(
                java.io.BufferedOutputStream(java.io.FileOutputStream(file))
            ).use { out ->
                out.writeInt(ids.size)
                for (id in ids) out.writeLong(id)
            }
        } catch (e: Exception) { /* resume is best-effort */ }
    }

    private fun readIds(file: File): List<Long> {
        return try {
            if (!file.exists()) return emptyList()
            java.io.DataInputStream(
                java.io.BufferedInputStream(java.io.FileInputStream(file))
            ).use { inp ->
                val n = inp.readInt()
                if (n < 0 || n > 500_000) return emptyList()
                List(n) { inp.readLong() }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }


    /** v49 root-cause fix: service survives activity destroy/recreate
     *  (fold/background/process pressure) but queueKind/folderQueueSongs
     *  are activity fields reset to NONE/empty, and restore only ran
     *  when nothing was loaded. The last song then ended with nobody
     *  starting the loop/next round. Re-adopt the persisted queue
     *  descriptor when the player already has a current item. */
    private fun rehydrateQueueFromSavedIfPlaying() {
        val c = controller ?: return
        if (queueKind != QueueKind.NONE) return
        val currentId = c.currentMediaItem?.mediaId?.toLongOrNull() ?: return
        if (songs.isEmpty()) return // retried after scan completes
        val saved = loadSavedPlayback() ?: return
        val source = readIds(sourceIdsFile()).mapNotNull { songById[it] }
        val queue = readIds(queueIdsFile()).mapNotNull { songById[it] }
        when (saved.kind) {
            QueueKind.FOLDER -> {
                val src = source.ifEmpty { queue }
                if (src.none { it.id == currentId }) return
                folderQueueSongs = src
                folderShuffle = saved.folderShuffle
                queueKind = QueueKind.FOLDER
                updateModeButtons()
            }
            QueueKind.SHUFFLE_ALL -> {
                val src = source.ifEmpty { queue }
                val idx = src.indexOfFirst { it.id == currentId }
                if (idx < 0) return
                shuffleAllOrder = src
                shuffleAllBaseIndex = idx - c.currentMediaItemIndex
                shuffleAllNext = shuffleAllBaseIndex + c.mediaItemCount
                folderQueueSongs = emptyList()
                queueKind = QueueKind.SHUFFLE_ALL
            }
            QueueKind.NONE -> return
        }
    }

    /** Persist queue + current song + position. No-op when nothing is
     *  loaded or queue kind is unknown (e.g. service survived an
     *  activity restart), so a relaunch never wipes the saved state
     *  before the user taps 繼續播放. */
    private fun savePlaybackState(forceQueue: Boolean = false) {
        val c = controller ?: return
        val item = c.currentMediaItem ?: return
        if (queueKind == QueueKind.NONE) return
        val currentId = item.mediaId.toLongOrNull() ?: return
        val queueIds = (0 until c.mediaItemCount).mapNotNull {
            c.getMediaItemAt(it).mediaId.toLongOrNull()
        }
        val sourceIds = when (queueKind) {
            QueueKind.FOLDER -> folderQueueSongs.map { it.id }
            QueueKind.SHUFFLE_ALL -> shuffleAllOrder.map { it.id }
            QueueKind.NONE -> emptyList()
        }
        var sig = queueKind.ordinal.toLong() * 31 + if (folderShuffle) 1 else 0
        for (id in queueIds) sig = sig * 1000003 + id
        for (id in sourceIds) sig = sig * 1000003 + id
        if (forceQueue || sig != lastQueueSignature) {
            writeIds(queueIdsFile(), queueIds)
            writeIds(sourceIdsFile(), sourceIds)
            lastQueueSignature = sig
        }
        val song = songById[currentId]
        val orderIndex = if (queueKind == QueueKind.SHUFFLE_ALL)
            shuffleAllBaseIndex + c.currentMediaItemIndex
        else c.currentMediaItemIndex
        getSharedPreferences("playback_state", MODE_PRIVATE).edit()
            .putString("kind", queueKind.name)
            .putLong("current_id", currentId)
            .putInt("order_index", orderIndex)
            .putLong("position_ms", c.currentPosition.coerceAtLeast(0))
            .putLong("duration_ms",
                if (c.duration > 0) c.duration else song?.durationMs ?: 0)
            .putString("title", song?.title
                ?: item.mediaMetadata.title?.toString() ?: "")
            .putString("artist", song?.artist
                ?: item.mediaMetadata.artist?.toString() ?: "")
            .putString("folder", song?.folder
                ?: folderQueueSongs.firstOrNull()?.folder ?: "")
            .putBoolean("folder_shuffle", folderShuffle)
            .commit()
    }

    private fun loadSavedPlayback(): SavedPlayback? {
        val prefs = getSharedPreferences("playback_state", MODE_PRIVATE)
        val kind = try {
            QueueKind.valueOf(prefs.getString("kind", "") ?: "")
        } catch (e: Exception) { return null }
        if (kind == QueueKind.NONE) return null
        val currentId = prefs.getLong("current_id", -1)
        if (currentId < 0) return null
        return SavedPlayback(
            kind = kind,
            currentId = currentId,
            orderIndex = prefs.getInt("order_index", 0),
            positionMs = prefs.getLong("position_ms", 0),
            durationMs = prefs.getLong("duration_ms", 0),
            title = prefs.getString("title", "") ?: "",
            artist = prefs.getString("artist", "") ?: "",
            folder = prefs.getString("folder", "") ?: "",
            folderShuffle = prefs.getBoolean("folder_shuffle", false)
        )
    }

    private fun clearSavedPlayback() {
        getSharedPreferences("playback_state", MODE_PRIVATE).edit().clear().commit()
        queueIdsFile().delete()
        sourceIdsFile().delete()
        lastQueueSignature = 0
    }

    /** Restore saved queue/position. Starts paused unless [autoplay];
     *  tapping the 繼續播放 bar opens karaoke paused so there is no
     *  surprise sound. Next/prev and auto-next-round work from the
     *  restored queue. Returns false (and clears state) if the saved
     *  song no longer exists. */
    private fun restoreSavedPlayback(openKaraoke: Boolean, autoplay: Boolean): Boolean {
        val saved = loadSavedPlayback() ?: return false
        val c = controller
        if (c == null || songs.isEmpty()) {
            pendingRestore = true
            pendingRestoreKaraoke = openKaraoke
            pendingRestoreAutoplay = autoplay
            Toast.makeText(this, "歌曲載入中…", Toast.LENGTH_SHORT).show()
            return false
        }
        val current = songById[saved.currentId]
        if (current == null) {
            clearSavedPlayback()
            syncMiniBar()
            Toast.makeText(this, "上次的歌曲已不存在", Toast.LENGTH_SHORT).show()
            return false
        }
        val queueSongs = readIds(queueIdsFile()).mapNotNull { songById[it] }
        val sourceSongs = readIds(sourceIdsFile()).mapNotNull { songById[it] }
        // finished song saved at the very end -> replay from start
        var pos = saved.positionMs.coerceAtLeast(0)
        if (saved.durationMs > 0 && pos >= saved.durationMs - 1500) pos = 0
        folderShuffle = saved.folderShuffle
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putBoolean("folder_shuffle", folderShuffle).apply()
        updateModeButtons()
        c.shuffleModeEnabled = false
        c.repeatMode = Player.REPEAT_MODE_OFF
        when (saved.kind) {
            QueueKind.FOLDER -> {
                val order = queueSongs.ifEmpty { listOf(current) }
                val idx = order.indexOfFirst { it.id == current.id }
                    .takeIf { it >= 0 }
                    ?: saved.orderIndex.coerceIn(0, order.size - 1)
                folderQueueSongs =
                    if (sourceSongs.any { it.id == current.id }) sourceSongs else order
                shuffleAllOrder = emptyList()
                shuffleAllNext = 0
                shuffleAllBaseIndex = 0
                queueKind = QueueKind.FOLDER
                c.setMediaItems(order.map { mediaItemOf(it) }, idx, pos)
            }
            QueueKind.SHUFFLE_ALL -> {
                val orderAll = sourceSongs.ifEmpty { queueSongs }
                    .ifEmpty { listOf(current) }
                val orderIndex = orderAll.indexOfFirst { it.id == current.id }
                    .takeIf { it >= 0 }
                    ?: saved.orderIndex.coerceIn(0, orderAll.size - 1)
                // feed a chunk with some previous songs included so
                // prev works, plus a full chunk ahead for next/top-up
                val start = maxOf(0, orderIndex - 100)
                val end = minOf(orderAll.size, start + SHUFFLE_CHUNK + 100)
                shuffleAllOrder = orderAll
                shuffleAllBaseIndex = start
                shuffleAllNext = end
                folderQueueSongs = emptyList()
                queueKind = QueueKind.SHUFFLE_ALL
                c.setMediaItems(
                    orderAll.subList(start, end).map { mediaItemOf(it) },
                    orderIndex - start, pos
                )
            }
            QueueKind.NONE -> return false
        }
        c.prepare()
        if (autoplay) c.play() else c.pause()
        miniBar.visibility = View.VISIBLE
        updatePlayButtons(autoplay)
        onSongChanged(c.currentMediaItem)
        savePlaybackState(forceQueue = true)
        if (openKaraoke) enterKaraoke()
        return true
    }

    private fun fmtTime(ms: Long): String {
        if (ms <= 0) return "0:00"
        val totalSec = ms / 1000
        return "%d:%02d".format(totalSec / 60, totalSec % 60)
    }
}
