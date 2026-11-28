package com.musicplayer.app.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.transition.platform.MaterialContainerTransformSharedElementCallback
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.common.util.concurrent.ListenableFuture
import com.musicplayer.app.BuildConfig
import com.musicplayer.app.R
import com.musicplayer.app.data.AlbumArtLoader
import com.musicplayer.app.data.BackupManager
import com.musicplayer.app.data.CoverFetcher
import com.musicplayer.app.data.FavoritesStore
import com.musicplayer.app.data.MusicRepository
import com.musicplayer.app.data.PlaybackStateStore
import com.musicplayer.app.data.Playlist
import com.musicplayer.app.data.PlaylistStore
import com.musicplayer.app.data.RatingStore
import com.musicplayer.app.data.Song
import com.musicplayer.app.data.TagEditor
import com.musicplayer.app.databinding.ActivityMainBinding
import com.musicplayer.app.player.LyricsManager
import com.musicplayer.app.player.PlaybackService
import com.musicplayer.app.player.PlayerConnection
import com.musicplayer.app.player.SilenceSkip
import com.musicplayer.app.player.VirtualizerManager
import com.musicplayer.app.player.VolumeBoost
import com.musicplayer.app.report.ErrorReporter
import com.musicplayer.app.update.ReleaseInfo
import com.musicplayer.app.update.UpdateChecker
import kotlinx.coroutines.launch

/**
 * Zeno Play main screen (v1.0.4): brand header with the app name on ONE
 * line, 7 tabs (CHANSONS / ALBUMS / ARTISTES / PLAYLISTS / ALARME /
 * DOSSIERS / PARAMÈTRES), the song library, the mini player, and the
 * settings tab
 * (language, formats, volume boost, notification preview, lyrics,
 * equalizer, tags, backup, battery, statistics, AMOLED, Android Auto,
 * privacy, about, updates).
 *
 * No category chips and no formats line in the library (removed by order).
 * All containers are match_parent / 0dp + weight — no fixed screen sizes.
 * Force full screen (immersive) via [FullScreenActivity].
 */
class MainActivity : FullScreenActivity() {

    private lateinit var binding: ActivityMainBinding

    private enum class Tab(val labelRes: Int) {
        SONGS(R.string.tab_songs),
        ALBUMS(R.string.tab_albums),
        ARTISTS(R.string.tab_artists),
        PLAYLISTS(R.string.tab_playlists),
        ALARME(R.string.tab_alarm),
        FOLDERS(R.string.tab_folders),
        SETTINGS(R.string.tab_settings)
    }

    private sealed class Filter {
        object None : Filter()
        data class Album(val name: String, val artist: String = "") : Filter()
        data class Artist(val name: String) : Filter()
        data class Folder(val name: String) : Filter()
        data class Playlist(val playlist: com.musicplayer.app.data.Playlist) : Filter()
        data class Smart(val type: SmartType) : Filter()
        object Favorites : Filter()
    }

    private enum class SmartType {
        ALL, MOST_PLAYED, RECENTLY_ADDED, RECENTLY_PLAYED, TOP_RATED
    }

    private var allSongs: List<Song> = emptyList()
    private var playlists: List<Playlist> = emptyList()
    private var favorites: Set<Long> = emptySet()
    private var currentTab: Tab = Tab.SONGS
    private var currentFilter: Filter = Filter.None
    private var searchQuery: String = ""

    private lateinit var songAdapter: SongAdapter
    private lateinit var groupAdapter: GroupAdapter
    private lateinit var smartAdapter: GroupAdapter
    private lateinit var playlistAdapter: PlaylistAdapter
    private lateinit var alarmScreen: AlarmScreen
    private val tabViews = mutableListOf<Pair<Tab, View>>()

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val handler = Handler(Looper.getMainLooper())
    private var controllerReady = false
    private var libraryReady = false

    /** v1.0.16 (M5): generation of the last library load — a newer load
     * invalidates an older one's results (loads run off the main thread
     * and can finish out of order). */
    private var libraryLoadGeneration = 0
    private var restoreDone = false

    private var updateCheckedThisLaunch = false
    private var pendingRelease: ReleaseInfo? = null
    private var updateInProgress = false

    /** When the library was last loaded — a tag edit after this reloads it. */
    private var lastLibraryLoadMs: Long = 0L

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val audioGranted = result[Manifest.permission.READ_MEDIA_AUDIO] == true ||
            result[Manifest.permission.READ_EXTERNAL_STORAGE] == true
        if (audioGranted) {
            loadSongs()
        } else {
            // v1.0.3: report denied audio permission so we know the user
            // sees an empty library because of a permission, not a bug.
            ErrorReporter.log(
                ErrorReporter.TYPE_PERMISSION,
                "Audio permission denied by user (library will be empty)"
            )
            Toast.makeText(this, getString(R.string.permission_needed), Toast.LENGTH_LONG).show()
        }
    }

    private val pickAudioLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            // v1.0.16 (m17): keep read access to the picked file after
            // the activity / process dies — without this the Uri stops
            // working and the picked song can never play again.
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: Exception) {
                // Not all providers grant persistable permission
                // (MediaStore Uris); the temporary grant still works
                // for this session.
            }
            var displayName: String? = null
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && idx >= 0) displayName = cursor.getString(idx)
            }
            val name = displayName ?: "Audio"
            val title = name.substringBeforeLast('.', name)
            val song = Song(
                id = -System.currentTimeMillis(),
                title = title,
                artist = getString(R.string.from_device),
                album = "",
                durationMs = 0L,
                uri = uri,
                fileName = name,
                folder = "",
                albumId = -1L,
                dateAdded = System.currentTimeMillis() / 1000,
                sizeBytes = 0L
            )
            allSongs = allSongs + song
            PlayerConnection.playSongs(allSongs, allSongs.indexOf(song))
            refreshContent()
        } catch (e: Exception) {
            ErrorReporter.log(
                ErrorReporter.TYPE_LIBRARY,
                "Picked audio file failed: ${e.message}",
                e
            )
        }
    }

    private val createBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val backup = BackupManager.buildBackup(this, allSongs)
            contentResolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(BackupManager.serialize(backup).toByteArray(Charsets.UTF_8))
            }
            Toast.makeText(this, getString(R.string.backup_exported), Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            ErrorReporter.log(
                ErrorReporter.TYPE_ERROR,
                "Backup export failed: ${e.message}",
                e
            )
            Toast.makeText(this, getString(R.string.backup_failed), Toast.LENGTH_SHORT).show()
        }
    }

    private val openBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val text = contentResolver.openInputStream(uri)?.bufferedReader()
                ?.use { it.readText() } ?: return@registerForActivityResult
            val result = BackupManager.restore(this, text, allSongs)
            if (result.ok) {
                playlists = PlaylistStore.load(this)
                favorites = FavoritesStore.getFavorites(this)
                refreshContent()
                Toast.makeText(this, getString(R.string.backup_imported), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, getString(R.string.backup_failed), Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            ErrorReporter.log(
                ErrorReporter.TYPE_ERROR,
                "Backup import failed: ${e.message}",
                e
            )
            Toast.makeText(this, getString(R.string.backup_failed), Toast.LENGTH_SHORT).show()
        }
    }

    private var m3uExportPlaylist: Playlist? = null
    private val createM3uLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("audio/x-mpegurl")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val playlist = m3uExportPlaylist ?: return@registerForActivityResult
        try {
            val songs = playlist.songIds.mapNotNull { id -> allSongs.firstOrNull { it.id == id } }
            val ok = BackupManager.exportM3u(this, playlist, songs, uri)
            Toast.makeText(
                this,
                getString(if (ok) R.string.m3u_exported else R.string.m3u_failed),
                Toast.LENGTH_SHORT
            ).show()
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.m3u_failed), Toast.LENGTH_SHORT).show()
        }
    }

    private val openM3uLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            var displayName: String? = null
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && idx >= 0) displayName = cursor.getString(idx)
            }
            val songs = BackupManager.importM3u(this, uri, allSongs)
            if (songs.isEmpty()) {
                Toast.makeText(this, getString(R.string.m3u_failed), Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            val name = displayName?.substringBeforeLast('.', displayName) ?: "M3U"
            val lists = PlaylistStore.load(this)
            lists.add(
                Playlist(
                    java.util.UUID.randomUUID().toString(),
                    name,
                    songs.map { it.id }.toMutableList()
                )
            )
            PlaylistStore.save(this, lists)
            playlists = lists
            refreshContent()
            Toast.makeText(
                this,
                getString(R.string.m3u_imported, songs.size),
                Toast.LENGTH_SHORT
            ).show()
        } catch (e: Exception) {
            ErrorReporter.log(
                ErrorReporter.TYPE_ERROR,
                "M3U import failed: ${e.message}",
                e
            )
            Toast.makeText(this, getString(R.string.m3u_failed), Toast.LENGTH_SHORT).show()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            refreshContent()
            updateMiniPlayer()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            refreshContent()
            updateMiniPlayer()
        }
    }

    private val controllerListener = object : MediaController.Listener {
        override fun onDisconnected(controller: MediaController) {
            if (PlayerConnection.controller == controller) PlayerConnection.controller = null
            controller.removeListener(playerListener)
            controllerReady = false
            // The service rebuilt its session (playback fallback). Reconnect.
            if (!isFinishing && !isDestroyed) connectController()
        }
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 500)
        }
    }

    /** Feeds the mini-player waveform (the chosen shape) with the
     * live spectrum — same data as the full player. */
    private val miniEqListener: (FloatArray) -> Unit = { magnitudes ->
        binding.miniEq.updateMagnitudes(magnitudes)
    }

    // ----- lifecycle -----

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // v1.0.16 (zombie notification): PlayerConnection needs an
        // application context to clear the X-dismissal flag when the
        // user starts playback again (the service sets it too).
        PlayerConnection.setAppContext(applicationContext)
        // Required glue for the MaterialContainerTransform shared-element
        // transition (v1.0.6 fix): without this callback the library never
        // tags the snapshot views, and the container transform crashes the
        // app when opening the full player.
        setExitSharedElementCallback(MaterialContainerTransformSharedElementCallback())
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        songAdapter = SongAdapter(
            songs = emptyList(),
            onClick = { song, index -> PlayerConnection.playSongs(filteredSongs(), index) },
            onAddToPlaylist = { song -> AddToPlaylistDialog.show(this, song) },
            onPlayNext = { song ->
                PlayerConnection.playNext(song)
                Toast.makeText(this, getString(R.string.added_next), Toast.LENGTH_SHORT).show()
            },
            onRemove = null,
            onFavorite = { song -> toggleFavorite(song) },
            onEditTags = { song -> openTagEditor(song) },
            onCreateRingtone = { song -> openRingtone(song) }
        )
        groupAdapter = GroupAdapter(emptyList(), onClick = { item -> onGroupClick(item) })
        smartAdapter = GroupAdapter(emptyList(), onClick = { item -> onGroupClick(item) })
        playlistAdapter = PlaylistAdapter(
            emptyList(),
            onClick = { playlist -> openPlaylist(playlist) },
            onDelete = { playlist -> confirmDeletePlaylist(playlist) }
        )
        binding.mainRecycler.layoutManager = LinearLayoutManager(this)
        binding.mainRecycler.adapter = songAdapter

        buildTabs()
        alarmScreen = AlarmScreen(this, binding.alarmTab)
        // v1.0.15: keep the alarm + FAB clear of the mini player.
        alarmScreen.setMiniPlayerVisible(binding.miniPlayerBar.visibility == View.VISIBLE)
        buildFormatChips()
        wireSettings()

        binding.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString() ?: ""
                refreshContent()
            }
        })
        binding.addButton.setOnClickListener { pickAudioLauncher.launch("audio/*") }
        binding.filterClear.setOnClickListener {
            currentFilter = Filter.None
            refreshContent()
        }
        binding.updateButton.setOnClickListener { checkForUpdate(manual = true) }
        binding.miniPlayPause.setOnClickListener { PlayerConnection.togglePlayPause() }
        binding.miniNext.setOnClickListener { PlayerConnection.next() }
        binding.miniPrev.setOnClickListener { PlayerConnection.previous() }
        binding.miniOpen.setOnClickListener {
            // Shared element: the cover grows into the full-player disc.
            // The shared view must be the container that carries the
            // transitionName ("cover") — a Shapeable MaterialCardView —
            // not the inner ImageView, otherwise the container transform
            // cannot morph it and the transition crashes (v1.0.5).
            TransitionHelper.startActivity(
                this,
                Intent(this, PlayerActivity::class.java),
                sharedView = binding.miniCoverCard,
                sharedName = "cover"
            )
        }

        // Theme colours on the brand name (gold -> cyan by default).
        val (accent, secondary) = ThemeColors.current(this)
        binding.brandName.paint.shader = android.graphics.LinearGradient(
            0f, 0f, binding.brandName.paint.measureText("Zeno Play"), 0f,
            intArrayOf(accent, secondary),
            null, android.graphics.Shader.TileMode.CLAMP
        )

        requestPermissionsIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        connectController()
        handler.post(progressRunnable)
        // Animated equalizer in the mini player (luxury option).
        com.musicplayer.app.player.VisualizerHub.addListener(miniEqListener)
        binding.miniEq.setMode(WaveformStyle.current(this))
        favorites = FavoritesStore.getFavorites(this)
        playlists = PlaylistStore.load(this)
        refreshContent()
        refreshBatteryStatus()
        if (!updateCheckedThisLaunch) {
            updateCheckedThisLaunch = true
            handler.postDelayed({ checkForUpdate(manual = false) }, 1500)
        }
        PlayerConnection.addVolumeListener(volumeSyncListener)
        // v1.0.8: the slider follows the device volume even while we were away.
        val currentVolume = PlaybackStateStore.loadVolume(this)
        binding.volumeSeek.progress = currentVolume
        updateVolumeUi(currentVolume)
        if (currentTab == Tab.ALARME) alarmScreen.start()
    }

    override fun onResume() {
        super.onResume()
        // Back from the "install unknown apps" settings screen: continue the update.
        val pending = pendingRelease
        if (pending != null && packageManager.canRequestPackageInstalls()) {
            pendingRelease = null
            downloadAndInstall(pending)
        }
        // v1.0.9: back from the tag editor after a successful edit — reload
        // the library so the new title/artist shows without restarting.
        if (libraryReady && TagEditor.lastSuccessfulEditMs > lastLibraryLoadMs) {
            loadSongs()
        }
        refreshBatteryStatus()
    }

    override fun onStop() {
        super.onStop()
        alarmScreen.stop()
        PlayerConnection.removeVolumeListener(volumeSyncListener)
        com.musicplayer.app.player.VisualizerHub.removeListener(miniEqListener)
        binding.miniEq.setPlaying(false)
        PlayerConnection.controller?.removeListener(playerListener)
        handler.removeCallbacks(progressRunnable)
    }

    override fun onDestroy() {
        PlayerConnection.controller?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        // v1.0.16 (zombie notification): releasing the future unbinds
        // the controller, but the static field used to keep pointing at
        // the dead controller — the widget receiver then took the
        // "controller exists" branch and drove a dead controller, so
        // its buttons silently did nothing. Drop the reference when
        // this activity is really going away (not on a config change,
        // where the new instance reconnects).
        if (isFinishing) PlayerConnection.controller = null
        super.onDestroy()
    }

    // ----- controller -----

    private fun connectController() {
        val existing = PlayerConnection.controller
        if (existing != null) {
            existing.addListener(playerListener)
            controllerReady = true
            tryRestore()
            refreshContent()
            updateMiniPlayer()
            return
        }
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token)
            .setListener(controllerListener)
            .buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                val c = future.get()
                PlayerConnection.controller = c
                c.addListener(playerListener)
                controllerReady = true
                tryRestore()
                refreshContent()
                updateMiniPlayer()
            } catch (e: Exception) {
                // Connection failed; playback controls stay hidden until reconnect.
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** Restores the last queue (paused) once the controller and library are ready. */
    private fun tryRestore() {
        if (restoreDone || !controllerReady || !libraryReady) return
        restoreDone = true
        try {
            val c = PlayerConnection.controller ?: return
            val hadItems = c.mediaItemCount > 0
            PlayerConnection.restoreSavedQueue(this, allSongs)
            if (!hadItems && c.mediaItemCount > 0) {
                Toast.makeText(this, getString(R.string.restore_queue_toast), Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            // Resume is best-effort; a failure must never break the launch.
        }
    }

    // ----- permissions / library -----

    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(
                Manifest.permission.READ_MEDIA_AUDIO,
                Manifest.permission.POST_NOTIFICATIONS,
                // v1.0.16 (F9): car mode needs the car device's class
                // (Android 12+ runtime permission).
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun requestPermissionsIfNeeded() {
        val needed = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            loadSongs()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun loadSongs() {
        // v1.0.16 (M5): the MediaStore scan + favorites + playlists used
        // to run on the main thread — a big library froze the launch.
        // Load off the main thread; the generation token keeps a stale
        // load from overwriting a newer one.
        val generation = ++libraryLoadGeneration
        Thread {
            // v1.0.16 (M5): `var` with initializers — a `val` declared
            // without one cannot be assigned inside try/catch (the
            // compiler cannot prove exactly-once assignment).
            var loaded: List<Song> = emptyList()
            var favs: Set<Long> = emptySet()
            var pls: List<Playlist> = emptyList()
            try {
                loaded = MusicRepository.loadSongs(this)
                favs = FavoritesStore.getFavorites(this)
                pls = PlaylistStore.load(this)
            } catch (e: Exception) {
                // v1.0.3: a library-load failure must never kill the launch.
                ErrorReporter.log(
                    ErrorReporter.TYPE_LIBRARY,
                    "Library load failed in MainActivity: ${e.message}",
                    e
                )
                loaded = emptyList()
                favs = emptySet()
                pls = emptyList()
            }
            runOnUiThread {
                if (generation != libraryLoadGeneration || isFinishing) return@runOnUiThread
                allSongs = loaded
                favorites = favs
                playlists = pls
                // v1.0.16 (M1): keep the queue loader's library in sync.
                PlayerActivity.MusicRepositoryHolder.library = loaded
                libraryReady = true
                lastLibraryLoadMs = System.currentTimeMillis()
                refreshContent()
                tryRestore()
                if (loaded.isEmpty()) {
                    Toast.makeText(this, getString(R.string.no_music_files), Toast.LENGTH_LONG).show()
                } else {
                    maybeShowBatteryDialog()
                }
            }
        }.start()
    }

    // ----- tabs -----

    private fun buildTabs() {
        binding.tabsRow.removeAllViews()
        tabViews.clear()
        for (tab in Tab.values()) {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), 0)
                isClickable = true
                isFocusable = true
            }
            val label = TextView(this).apply {
                text = getString(tab.labelRes)
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val underline = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(3)
                ).apply { topMargin = dp(7) }
                setBackgroundResource(R.drawable.bg_tab_underline)
            }
            container.addView(label)
            container.addView(underline)
            container.setOnClickListener { setTab(tab) }
            binding.tabsRow.addView(container)
            tabViews.add(tab to container)
        }
        updateTabSelection()
    }

    private fun updateTabSelection() {
        val (accent, _) = ThemeColors.current(this)
        for ((tab, container) in tabViews) {
            val selected = tab == currentTab
            val label = (container as LinearLayout).getChildAt(0) as TextView
            val underline = container.getChildAt(1)
            label.setTextColor(
                if (selected) accent else getColor(R.color.zeno_ink2)
            )
            underline.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun setTab(tab: Tab) {
        currentTab = tab
        updateTabSelection()
        val isSettings = tab == Tab.SETTINGS
        val isAlarm = tab == Tab.ALARME
        binding.mainRecycler.visibility =
            if (isSettings || isAlarm) View.GONE else View.VISIBLE
        binding.settingsScroll.visibility = if (isSettings) View.VISIBLE else View.GONE
        binding.alarmContainer.visibility = if (isAlarm) View.VISIBLE else View.GONE
        binding.searchRow.visibility = if (tab == Tab.SONGS) View.VISIBLE else View.GONE
        binding.counterText.visibility = if (tab == Tab.SONGS) View.VISIBLE else View.GONE
        binding.filterBanner.visibility =
            if (tab == Tab.SONGS && currentFilter != Filter.None) View.VISIBLE else View.GONE
        binding.mainRecycler.layoutManager = when (tab) {
            Tab.ALBUMS -> GridLayoutManager(this, if (AppTheme.isTablet(this)) 3 else 2)
            else -> LinearLayoutManager(this)
        }
        if (isAlarm) alarmScreen.start() else alarmScreen.stop()
        refreshContent()
        // Motion: light slide / stagger between tabs.
        TransitionHelper.applyTabSwitch(binding.mainRecycler, this)
    }

    // ----- content -----

    private fun filteredSongs(): List<Song> {
        val q = searchQuery.trim()
        // v1.0.16 (M6): the smart lists and the playlist id list were
        // recomputed inside the filter lambda for EVERY song (O(n^2)) —
        // compute them once here, as id sets.
        val smartIds: Set<Long>? = when (val f = currentFilter) {
            is Filter.Smart -> when (f.type) {
                SmartType.ALL -> null
                SmartType.MOST_PLAYED -> PlayerConnection.mostPlayed(this, allSongs).map { it.id }.toSet()
                SmartType.RECENTLY_ADDED -> PlayerConnection.recentlyAdded(allSongs).map { it.id }.toSet()
                SmartType.RECENTLY_PLAYED -> PlayerConnection.recentlyPlayed(this, allSongs).map { it.id }.toSet()
                // v1.0.16 (F5): 4★ and up.
                SmartType.TOP_RATED -> allSongs.filter {
                    RatingStore.getRating(this, it.id) >= 4
                }.map { it.id }.toSet()
            }
            else -> null
        }
        val playlistIds: Set<Long>? =
            (currentFilter as? Filter.Playlist)?.playlist?.songIds?.toSet()
        return allSongs.filter { song ->
            val filterOk = when (val f = currentFilter) {
                is Filter.None -> true
                // v1.0.16 (m19): match artist + album — two albums with
                // the same name by different artists no longer merge.
                is Filter.Album -> song.album == f.name &&
                    (f.artist.isEmpty() || song.artist == f.artist)
                is Filter.Artist -> song.artist == f.name
                is Filter.Folder -> song.folder == f.name
                is Filter.Playlist -> playlistIds?.contains(song.id) == true
                is Filter.Smart -> smartIds?.contains(song.id) ?: true
                is Filter.Favorites -> favorites.contains(song.id)
            }
            val queryOk = q.isEmpty() || MusicRepository.matchesQuery(song, MusicRepository.normalizeForSearch(q))
            filterOk && queryOk
        }
    }

    private fun refreshContent() {
        if (!::songAdapter.isInitialized) return
        val current = PlayerConnection.currentSong()
        when (currentTab) {
            Tab.SONGS -> {
                val list = filteredSongs()
                binding.mainRecycler.adapter = songAdapter
                songAdapter.submitList(list)
                songAdapter.submitState(favorites, current?.id, PlayerConnection.isPlaying())
                binding.counterText.text = getString(R.string.songs_count, list.size)
            }
            Tab.ALBUMS -> {
                binding.mainRecycler.adapter = groupAdapter
                val items = MusicRepository.albumsOf(allSongs).map { album ->
                    GroupAdapter.GroupItem(
                        id = "album:${album.name}",
                        title = album.name,
                        subtitle = "${album.artist} · ${getString(R.string.songs_count, album.songs.size)}",
                        card = true,
                        tag = Filter.Album(album.name, album.artist)
                    )
                }
                groupAdapter.submitList(items)
            }
            Tab.ARTISTS -> {
                binding.mainRecycler.adapter = groupAdapter
                val items = MusicRepository.artistsOf(allSongs).map { artist ->
                    GroupAdapter.GroupItem(
                        id = "artist:${artist.name}",
                        title = artist.name,
                        subtitle = getString(R.string.songs_count, artist.songs.size),
                        tag = Filter.Artist(artist.name)
                    )
                }
                groupAdapter.submitList(items)
            }
            Tab.PLAYLISTS -> {
                val smartItems = listOf(
                    GroupAdapter.GroupItem(
                        "smart:all", getString(R.string.all_songs),
                        getString(R.string.all_library_sub), tag = Filter.Smart(SmartType.ALL)
                    ),
                    GroupAdapter.GroupItem(
                        "smart:most", getString(R.string.most_played),
                        getString(R.string.smart_playlist_sub),
                        tag = Filter.Smart(SmartType.MOST_PLAYED)
                    ),
                    GroupAdapter.GroupItem(
                        "smart:recent", getString(R.string.recently_added),
                        getString(R.string.smart_playlist_sub),
                        tag = Filter.Smart(SmartType.RECENTLY_ADDED)
                    ),
                    GroupAdapter.GroupItem(
                        "smart:played", getString(R.string.recently_played),
                        getString(R.string.smart_playlist_sub),
                        tag = Filter.Smart(SmartType.RECENTLY_PLAYED)
                    ),
                    GroupAdapter.GroupItem(
                        "smart:top", getString(R.string.top_rated),
                        getString(R.string.top_rated_sub),
                        tag = Filter.Smart(SmartType.TOP_RATED)
                    ),
                    GroupAdapter.GroupItem(
                        "smart:fav", getString(R.string.filter_favorites),
                        getString(R.string.favorites_sub), tag = Filter.Favorites
                    ),
                    GroupAdapter.GroupItem(
                        "create", getString(R.string.create_playlist), "",
                        tag = "create"
                    )
                )
                smartAdapter.submitList(smartItems)
                playlistAdapter.submitList(playlists)
                binding.mainRecycler.adapter = ConcatAdapter(smartAdapter, playlistAdapter)
            }
            Tab.FOLDERS -> {
                binding.mainRecycler.adapter = groupAdapter
                val items = MusicRepository.foldersOf(allSongs).map { folder ->
                    GroupAdapter.GroupItem(
                        id = "folder:${folder.name}",
                        title = folder.name,
                        subtitle = getString(R.string.songs_count, folder.songs.size),
                        tag = Filter.Folder(folder.name)
                    )
                }
                groupAdapter.submitList(items)
            }
            Tab.ALARME -> {
                alarmScreen.refresh()
            }
            Tab.SETTINGS -> {
                // Static settings content; nothing to refresh here except
                // the notification preview, handled by updateMiniPlayer().
            }
        }
        updateFilterBanner()
        updateMiniPlayer()
    }

    private fun updateFilterBanner() {
        val label = when (val f = currentFilter) {
            is Filter.None -> null
            is Filter.Album -> getString(R.string.filter_album, f.name)
            is Filter.Artist -> getString(R.string.filter_artist, f.name)
            is Filter.Folder -> getString(R.string.filter_folder, f.name)
            is Filter.Playlist -> f.playlist.name
            is Filter.Smart -> when (f.type) {
                SmartType.ALL -> getString(R.string.all_songs)
                SmartType.MOST_PLAYED -> getString(R.string.most_played)
                SmartType.RECENTLY_ADDED -> getString(R.string.recently_added)
                SmartType.RECENTLY_PLAYED -> getString(R.string.recently_played)
                SmartType.TOP_RATED -> getString(R.string.top_rated)
            }
            is Filter.Favorites -> getString(R.string.filter_favorites)
        }
        binding.filterBanner.visibility =
            if (currentTab == Tab.SONGS && label != null) View.VISIBLE else View.GONE
        if (label != null) binding.filterLabel.text = label
    }

    private fun onGroupClick(item: GroupAdapter.GroupItem) {
        when (val tag = item.tag) {
            "create" -> CreatePlaylistDialog.show(this)
            is Filter -> {
                currentFilter = tag
                setTab(Tab.SONGS)
            }
        }
    }

    private fun openPlaylist(playlist: Playlist) {
        val intent = Intent(this, PlaylistDetailActivity::class.java)
        intent.putExtra(PlaylistDetailActivity.EXTRA_PLAYLIST_ID, playlist.id)
        TransitionHelper.startActivity(this, intent)
    }

    private fun confirmDeletePlaylist(playlist: Playlist) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.delete_playlist))
            .setMessage(getString(R.string.delete_playlist_confirm))
            .setPositiveButton(getString(R.string.delete)) { _, _ ->
                PlaylistStore.delete(this, playlist.id)
                refreshPlaylists()
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    fun refreshPlaylists() {
        playlists = PlaylistStore.load(this)
        if (currentTab == Tab.PLAYLISTS) refreshContent()
    }

    private fun toggleFavorite(song: Song) {
        if (favorites.contains(song.id)) {
            FavoritesStore.removeFavorite(this, song.id)
        } else {
            FavoritesStore.addFavorite(this, song.id)
        }
        favorites = FavoritesStore.getFavorites(this)
        refreshContent()
    }

    private fun openTagEditor(song: Song) {
        TransitionHelper.startActivity(this, TagEditActivity.intent(this, listOf(song.id)))
    }

    private fun openRingtone(song: Song) {
        TransitionHelper.startActivity(this, RingtoneActivity.intent(this, song.id))
    }

    // ----- mini player -----

    private fun updateMiniPlayer() {
        val song = PlayerConnection.currentSong()
        if (song == null) {
            binding.miniPlayerBar.visibility = View.GONE
            // v1.0.15: the alarm + FAB drops back down when no song is loaded.
            if (::alarmScreen.isInitialized) alarmScreen.setMiniPlayerVisible(false)
            binding.notifTitle.text = getString(R.string.no_song)
            binding.notifArtist.text = ""
            return
        }
        binding.miniPlayerBar.visibility = View.VISIBLE
        // v1.0.15: lift the alarm + FAB above the mini player.
        if (::alarmScreen.isInitialized) alarmScreen.setMiniPlayerVisible(true)
        binding.miniTitle.text = song.title
        binding.miniTitle.isSelected = true
        binding.miniArtist.text = song.artist
        binding.miniPlayPause.setImageResource(
            if (PlayerConnection.isPlaying()) R.drawable.ic_pause else R.drawable.ic_play
        )
        // Mini waveform: the chosen shape, visible + animated while
        // playing (luxury option).
        val miniEqOn = LuxuryPrefs.miniEqEnabled(this)
        binding.miniEq.visibility =
            if (miniEqOn && PlayerConnection.isPlaying()) View.VISIBLE else View.GONE
        binding.miniEq.setMode(WaveformStyle.current(this))
        binding.miniEq.setPlaying(PlayerConnection.isPlaying())
        val index = PlayerConnection.currentIndex()
        val total = PlayerConnection.songs.size
        binding.miniPosition.text =
            if (index >= 0 && total > 0) "${index + 1}/$total" else ""
        // Hide prev/next on narrow screens (the reference keeps only play).
        val narrow = resources.configuration.screenWidthDp < 560
        binding.miniPrev.visibility = if (narrow) View.GONE else View.VISIBLE
        binding.miniNext.visibility = if (narrow) View.GONE else View.VISIBLE
        // Notification preview in the settings tab.
        binding.notifTitle.text = song.title
        binding.notifArtist.text = song.artist
        binding.notifPlayPause.setImageResource(
            if (PlayerConnection.isPlaying()) R.drawable.ic_pause else R.drawable.ic_play
        )
        // Real cover (background thread, cached); fallback = the Z logo
        // without any square (the transparent mark).
        binding.miniCover.tag = song.id
        Thread {
            try {
                val bitmap = AlbumArtLoader.loadTrackCover(this, song)
                runOnUiThread {
                    if (binding.miniCover.tag != song.id) return@runOnUiThread
                    if (bitmap != null) {
                        binding.miniCover.setImageBitmap(bitmap)
                        binding.notifCover.setImageBitmap(bitmap)
                    } else {
                        binding.miniCover.setImageResource(R.drawable.zeno_logo_mark)
                        binding.notifCover.setImageResource(R.drawable.zeno_logo_mark)
                    }
                }
            } catch (e: Exception) {
            }
        }.start()
        updateProgress()
    }

    private fun updateProgress() {
        val duration = PlayerConnection.durationMs()
        val position = PlayerConnection.currentPositionMs()
        if (duration > 0) {
            binding.miniProgress.max = 1000
            binding.miniProgress.progress = ((position * 1000L) / duration).toInt().coerceIn(0, 1000)
        } else {
            binding.miniProgress.progress = 0
        }
    }

    // ----- settings -----

    private fun buildFormatChips() {
        val formats = listOf(
            "MP3", "AAC", "M4A", "FLAC", "WAV", "OGG", "OPUS",
            "WMA", "AIFF", "ALAC", "AMR"
            // v1.0.16 (m18): MIDI removed — the chip listed it, but the
            // app cannot play MIDI files at all.
        )
        val grid = binding.formatsGrid
        grid.removeAllViews()
        for (format in formats) {
            val chip = TextView(this).apply {
                text = format
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.zeno_ink2))
                setBackgroundResource(R.drawable.bg_chip)
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(6), dp(10), dp(6))
            }
            val params = GridLayout.LayoutParams().apply {
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
            grid.addView(chip, params)
        }
    }

    // v1.0.8: the slider follows the DEVICE volume (hardware keys,
    // notification, Android Auto) — updated live via PlayerConnection.
    private val volumeSyncListener: (Int) -> Unit = { percent ->
        binding.volumeSeek.progress = percent
        updateVolumeUi(percent)
    }

    private fun wireSettings() {
        updateLanguageSelection()
        binding.langFrBtn.setOnClickListener { changeLanguage(LocaleHelper.LANG_FR) }
        binding.langArBtn.setOnClickListener { changeLanguage(LocaleHelper.LANG_AR) }
        binding.langEnBtn.setOnClickListener { changeLanguage(LocaleHelper.LANG_EN) }

        // Volume boost 0..200%.
        val volume = PlaybackStateStore.loadVolume(this)
        binding.volumeSeek.progress = volume
        updateVolumeUi(volume)
        binding.volumeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                PlayerConnection.setVolumePercent(progress, this@MainActivity)
                updateVolumeUi(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Notification preview buttons (functional).
        binding.notifPrev.setOnClickListener { PlayerConnection.previous() }
        binding.notifPlayPause.setOnClickListener { PlayerConnection.togglePlayPause() }
        binding.notifNext.setOnClickListener { PlayerConnection.next() }
        binding.notifClose.setOnClickListener { PlayerConnection.pause() }

        // Lyrics auto-fetch (opt-in, OFF by default).
        binding.lyricsSwitch.isChecked = LyricsManager.isAutoFetchEnabled(this)
        binding.lyricsSwitch.setOnCheckedChangeListener { _, checked ->
            LyricsManager.setAutoFetchEnabled(this, checked)
        }

        // v1.0.16 (F2): skip silence + sensitivity.
        binding.silenceSkipSwitch.isChecked = SilenceSkip.isEnabled(this)
        binding.silenceSkipSwitch.setOnCheckedChangeListener { _, checked ->
            SilenceSkip.setEnabled(this, checked)
        }
        refreshSilenceSensLabel()
        binding.silenceSensBtn.setOnClickListener {
            showThreeChoiceDialog(
                R.string.silence_sensitivity,
                listOf(
                    R.string.sensitivity_low, R.string.sensitivity_medium,
                    R.string.sensitivity_high
                ),
                SilenceSkip.sensitivity(this)
            ) { SilenceSkip.setSensitivity(this, it); refreshSilenceSensLabel() }
        }

        // v1.0.16 (F3): 3D surround / Virtualizer + strength.
        binding.virtualizerSwitch.isChecked = VirtualizerManager.isEnabled(this)
        binding.virtualizerSwitch.setOnCheckedChangeListener { _, checked ->
            VirtualizerManager.setEnabled(this, checked)
        }
        refreshVirtualizerLabel()
        binding.virtualizerStrengthBtn.setOnClickListener {
            showThreeChoiceDialog(
                R.string.virtualizer_strength,
                listOf(
                    R.string.strength_light, R.string.strength_medium,
                    R.string.strength_strong
                ),
                VirtualizerManager.strength(this)
            ) { VirtualizerManager.setStrength(this, it); refreshVirtualizerLabel() }
        }

        // v1.0.16 (F4): auto-download of missing covers (on by default).
        binding.coverDownloadSwitch.isChecked = CoverFetcher.isAutoDownloadEnabled(this)
        binding.coverDownloadSwitch.setOnCheckedChangeListener { _, checked ->
            CoverFetcher.setAutoDownloadEnabled(this, checked)
        }

        // v1.0.16 (F6): listening history.
        binding.historyOpenBtn.setOnClickListener {
            TransitionHelper.startActivity(this, HistoryActivity.intent(this))
        }

        binding.eqOpenBtn.setOnClickListener {
            TransitionHelper.startActivity(this, EqActivity.intent(this))
        }
        binding.tagsOpenBtn.setOnClickListener {
            TransitionHelper.startActivity(this, TagEditActivity.intent(this, emptyList()))
        }
        binding.statsOpenBtn.setOnClickListener {
            TransitionHelper.startActivity(this, StatsActivity.intent(this))
        }

        // Motion style picker (22 types + the luxurious default).
        refreshMotionLabel()
        binding.motionCard.setOnClickListener { showMotionDialog() }

        // Waveform shape picker (20 shapes, default = circular smoke).
        // The shape applies everywhere at once: full player AND the
        // mini player on the main screen.
        refreshWaveformLabel()
        binding.waveformCard.setOnClickListener { showWaveformDialog() }

        // Luxury options.
        refreshLuxuryLabels()
        binding.blurSwitch.isChecked = LuxuryPrefs.blurEnabled(this)
        binding.blurSwitch.setOnCheckedChangeListener { _, checked ->
            LuxuryPrefs.setBlurEnabled(this, checked)
        }
        binding.blurStrengthBtn.setOnClickListener {
            showThreeChoiceDialog(
                R.string.luxury_blur,
                listOf(R.string.blur_light, R.string.blur_medium, R.string.blur_strong),
                LuxuryPrefs.blurStrength(this)
            ) { LuxuryPrefs.setBlurStrength(this, it); refreshLuxuryLabels() }
        }
        binding.gyroSwitch.isChecked = LuxuryPrefs.gyroEnabled(this)
        binding.gyroSwitch.setOnCheckedChangeListener { _, checked ->
            LuxuryPrefs.setGyroEnabled(this, checked)
        }
        binding.gyroSensBtn.setOnClickListener {
            showThreeChoiceDialog(
                R.string.luxury_gyro,
                listOf(
                    R.string.sensitivity_low, R.string.sensitivity_medium,
                    R.string.sensitivity_high
                ),
                LuxuryPrefs.gyroSensitivity(this)
            ) { LuxuryPrefs.setGyroSensitivity(this, it); refreshLuxuryLabels() }
        }
        binding.hapticsSwitch.isChecked = LuxuryPrefs.hapticsEnabled(this)
        binding.hapticsSwitch.setOnCheckedChangeListener { _, checked ->
            LuxuryPrefs.setHapticsEnabled(this, checked)
        }
        binding.hapticsStrengthBtn.setOnClickListener {
            showThreeChoiceDialog(
                R.string.luxury_haptics,
                listOf(R.string.strength_light, R.string.strength_medium, R.string.strength_strong),
                LuxuryPrefs.hapticsStrength(this)
            ) { LuxuryPrefs.setHapticsStrength(this, it); refreshLuxuryLabels() }
        }
        binding.particlesSwitch.isChecked = LuxuryPrefs.particlesEnabled(this)
        binding.particlesSwitch.setOnCheckedChangeListener { _, checked ->
            LuxuryPrefs.setParticlesEnabled(this, checked)
        }
        binding.particlesDensityBtn.setOnClickListener {
            showThreeChoiceDialog(
                R.string.luxury_particles,
                listOf(R.string.density_few, R.string.density_medium, R.string.density_many),
                LuxuryPrefs.particlesDensity(this)
            ) { LuxuryPrefs.setParticlesDensity(this, it); refreshLuxuryLabels() }
        }
        binding.miniEqSwitch.isChecked = LuxuryPrefs.miniEqEnabled(this)
        binding.miniEqSwitch.setOnCheckedChangeListener { _, checked ->
            LuxuryPrefs.setMiniEqEnabled(this, checked)
            updateMiniPlayer()
        }
        binding.miniEqStyleBtn.setOnClickListener { showWaveformDialog() }
        binding.karaokeBtn.setOnClickListener {
            val next = if (LuxuryPrefs.karaokeMode(this) == 0) 1 else 0
            LuxuryPrefs.setKaraokeMode(this, next)
            refreshLuxuryLabels()
        }
        binding.doubletapSwitch.isChecked = LuxuryPrefs.doubleTapLikeEnabled(this)
        binding.doubletapSwitch.setOnCheckedChangeListener { _, checked ->
            LuxuryPrefs.setDoubleTapLikeEnabled(this, checked)
        }
        binding.wrappedBtn.setOnClickListener {
            TransitionHelper.startActivity(this, Intent(this, WrappedActivity::class.java))
        }
        binding.wrappedPeriodBtn.setOnClickListener {
            val next = if (LuxuryPrefs.wrappedPeriod(this) == 0) 1 else 0
            LuxuryPrefs.setWrappedPeriod(this, next)
            refreshLuxuryLabels()
        }
        binding.lockSwitch.isChecked = LuxuryPrefs.lockScreenEnabled(this)
        binding.lockSwitch.setOnCheckedChangeListener { _, checked ->
            LuxuryPrefs.setLockScreenEnabled(this, checked)
        }
        binding.themeBtn.setOnClickListener {
            val modes = listOf(
                ThemeColors.MODE_ZENO to R.string.theme_zeno,
                ThemeColors.MODE_PINK to R.string.theme_pink,
                ThemeColors.MODE_AUTO to R.string.theme_auto
            )
            val labels = modes.map { getString(it.second) }.toTypedArray()
            val checked = modes.indexOfFirst { it.first == LuxuryPrefs.themeMode(this) }
                .coerceAtLeast(0)
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.luxury_theme)
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    LuxuryPrefs.setThemeMode(this, modes[which].first)
                    refreshLuxuryLabels()
                    updateTabSelection()
                    recreate()
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        // Self-test (temporary module — see SelfTest.kt).
        binding.selftestBtn.setOnClickListener {
            TransitionHelper.startActivity(this, Intent(this, SelfTestActivity::class.java))
        }

        binding.backupExportBtn.setOnClickListener {
            createBackupLauncher.launch("zeno-play-backup.json")
        }
        binding.backupImportBtn.setOnClickListener {
            openBackupLauncher.launch(arrayOf("application/json"))
        }
        binding.m3uExportBtn.setOnClickListener { pickPlaylistForM3uExport() }
        binding.m3uImportBtn.setOnClickListener {
            openM3uLauncher.launch(arrayOf("*/*"))
        }

        binding.batteryBtn.setOnClickListener { requestBatteryExemption() }
        binding.updateCheckBtn.setOnClickListener { checkForUpdate(manual = true) }

        // Contact us on WhatsApp (report a problem / suggest a feature).
        binding.contactBtn.setOnClickListener { openWhatsAppChat() }

        // AMOLED black theme.
        binding.amoledSwitch.isChecked = AppTheme.isAmoled(this)
        binding.amoledSwitch.setOnCheckedChangeListener { _, checked ->
            AppTheme.setAmoled(this, checked)
            recreate()
        }
    }

    private fun refreshMotionLabel() {
        binding.motionValue.text = getString(MotionStyle.current(this).labelRes)
    }

    private fun refreshWaveformLabel() {
        binding.waveformValue.text = getString(
            WaveformStyle.LABELS[WaveformStyle.current(this)]
        )
    }

    /** v1.0.16 (F2): silence-skip sensitivity label (low / medium / high). */
    private fun refreshSilenceSensLabel() {
        binding.silenceSensBtn.text = getString(
            when (SilenceSkip.sensitivity(this)) {
                0 -> R.string.sensitivity_low
                2 -> R.string.sensitivity_high
                else -> R.string.sensitivity_medium
            }
        )
    }

    /** v1.0.16 (F3): virtualizer strength label (light / medium / strong). */
    private fun refreshVirtualizerLabel() {
        binding.virtualizerStrengthBtn.text = getString(
            when (VirtualizerManager.strength(this)) {
                0 -> R.string.strength_light
                2 -> R.string.strength_strong
                else -> R.string.strength_medium
            }
        )
    }

    /** Waveform shape picker (20 shapes): the choice applies
     * immediately to the full player AND to the mini player on the
     * main screen. */
    private fun showWaveformDialog() {
        val labels = WaveformStyle.LABELS.map { getString(it) }.toTypedArray()
        val checked = WaveformStyle.current(this)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.waveform_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                WaveformStyle.set(this, which)
                binding.miniEq.setMode(which)
                refreshWaveformLabel()
                refreshLuxuryLabels()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showMotionDialog() {
        val styles = MotionStyle.values()
        val labels = styles.map { getString(it.labelRes) }.toTypedArray()
        val checked = styles.indexOf(MotionStyle.current(this)).coerceAtLeast(0)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.motion_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                MotionStyle.set(this, styles[which])
                refreshMotionLabel()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** A 3-option picker (light/medium/strong etc.) for luxury settings. */
    private fun showThreeChoiceDialog(
        titleRes: Int,
        optionRes: List<Int>,
        checked: Int,
        onPick: (Int) -> Unit
    ) {
        val labels = optionRes.map { getString(it) }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                onPick(which)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun refreshLuxuryLabels() {
        binding.blurStrengthBtn.text = getString(
            when (LuxuryPrefs.blurStrength(this)) {
                0 -> R.string.blur_light
                2 -> R.string.blur_strong
                else -> R.string.blur_medium
            }
        )
        binding.gyroSensBtn.text = getString(
            when (LuxuryPrefs.gyroSensitivity(this)) {
                0 -> R.string.sensitivity_low
                2 -> R.string.sensitivity_high
                else -> R.string.sensitivity_medium
            }
        )
        binding.hapticsStrengthBtn.text = getString(
            when (LuxuryPrefs.hapticsStrength(this)) {
                0 -> R.string.strength_light
                2 -> R.string.strength_strong
                else -> R.string.strength_medium
            }
        )
        binding.particlesDensityBtn.text = getString(
            when (LuxuryPrefs.particlesDensity(this)) {
                0 -> R.string.density_few
                2 -> R.string.density_many
                else -> R.string.density_medium
            }
        )
        binding.miniEqStyleBtn.text = getString(
            WaveformStyle.LABELS[WaveformStyle.current(this)]
        )
        binding.karaokeBtn.text = getString(
            if (LuxuryPrefs.karaokeMode(this) == 1) R.string.karaoke_word else R.string.karaoke_line
        )
        binding.wrappedPeriodBtn.text = getString(
            if (LuxuryPrefs.wrappedPeriod(this) == 1) R.string.wrapped_monthly
            else R.string.wrapped_yearly
        )
        binding.themeBtn.text = getString(
            when (LuxuryPrefs.themeMode(this)) {
                ThemeColors.MODE_PINK -> R.string.theme_pink
                ThemeColors.MODE_AUTO -> R.string.theme_auto
                else -> R.string.theme_zeno
            }
        )
    }

    private fun updateLanguageSelection() {
        val lang = LocaleHelper.savedLanguage(this)
        val buttons = mapOf(
            binding.langFrBtn to LocaleHelper.LANG_FR,
            binding.langArBtn to LocaleHelper.LANG_AR,
            binding.langEnBtn to LocaleHelper.LANG_EN
        )
        buttons.forEach { (button, code) ->
            val selected = code == lang
            button.setBackgroundResource(
                if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip
            )
            button.setTextColor(
                getColor(if (selected) R.color.zeno_on_gradient else R.color.zeno_ink2)
            )
        }
    }

    private fun changeLanguage(lang: String) {
        if (lang == LocaleHelper.savedLanguage(this)) return
        LocaleHelper.setLanguage(this, lang)
        recreate()
    }

    private fun updateVolumeUi(percent: Int) {
        binding.volumeValue.text = "$percent%"
        if (percent > 100) {
            binding.boostBadge.visibility = View.VISIBLE
            binding.boostBadge.text = getString(R.string.boost_badge, percent - 100)
        } else {
            binding.boostBadge.visibility = View.GONE
        }
    }

    // ----- Contact us (WhatsApp) -----
    // Opens a WhatsApp chat with the developer (report a problem or suggest
    // a feature). If WhatsApp is not installed, the link opens in the browser.
    private fun openWhatsAppChat() {
        val url = "https://wa.me/21624835518"
        try {
            val whatsappIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                setPackage("com.whatsapp")
            }
            startActivity(whatsappIntent)
        } catch (e: ActivityNotFoundException) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e2: ActivityNotFoundException) {
                Toast.makeText(this, R.string.contact_no_browser, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun pickPlaylistForM3uExport() {
        if (playlists.isEmpty()) {
            Toast.makeText(this, getString(R.string.no_playlists), Toast.LENGTH_SHORT).show()
            return
        }
        val names = playlists.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.m3u_export))
            .setItems(names) { _, which ->
                m3uExportPlaylist = playlists[which]
                createM3uLauncher.launch("${playlists[which].name}.m3u")
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    // ----- battery optimization -----

    private fun isBatteryExempt(): Boolean {
        return try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (e: Exception) {
            false
        }
    }

    private fun refreshBatteryStatus() {
        if (!::binding.isInitialized) return
        binding.batteryStatus.text = getString(
            if (isBatteryExempt()) R.string.battery_exempted else R.string.battery_not_exempted
        )
    }

    private fun requestBatteryExemption() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (e: Exception) {
            // Fallback: open the battery settings list.
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
            }
        }
    }

    private fun maybeShowBatteryDialog() {
        try {
            val prefs = getSharedPreferences("zeno_onboarding", MODE_PRIVATE)
            if (prefs.getBoolean("battery_asked", false)) return
            if (isBatteryExempt()) return
            prefs.edit().putBoolean("battery_asked", true).apply()
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.battery_ask_title))
                .setMessage(getString(R.string.battery_ask_msg))
                .setPositiveButton(getString(R.string.battery_ask_button)) { _, _ ->
                    requestBatteryExemption()
                }
                .setNegativeButton(getString(R.string.battery_ask_later), null)
                .show()
        } catch (e: Exception) {
            // The guidance dialog must never break the launch.
        }
    }

    // ----- in-app updates from GitHub -----

    private fun checkForUpdate(manual: Boolean) {
        if (updateInProgress) return
        lifecycleScope.launch {
            try {
                val latest = UpdateChecker.fetchLatest()
                if (latest == null) {
                    if (manual) {
                        ErrorReporter.log(
                            ErrorReporter.TYPE_UPDATE,
                            "Manual update check failed (no response)"
                        )
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.update_error),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@launch
                }
                if (!UpdateChecker.isNewer(latest.tag, BuildConfig.VERSION_NAME)) {
                    if (manual) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.update_none),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@launch
                }
                showUpdateAvailableDialog(latest)
            } catch (e: Exception) {
                // The update dialog / flow must never crash the app.
                ErrorReporter.log(
                    ErrorReporter.TYPE_UPDATE,
                    "Update check flow failed: ${e.message}",
                    e
                )
                if (manual) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.update_error),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    /** v1.0.15: the update prompt is a Zeno-identity centred dialog
     *  (approved mockup 1) instead of the plain system AlertDialog.
     *  Same behaviour: Installer starts the download, Plus tard dismisses.
     *  The version badge is dynamic — never a hardcoded version. */
    private fun showUpdateAvailableDialog(latest: ReleaseInfo) {
        val dialog = android.app.Dialog(this)
        val d = com.musicplayer.app.databinding.DialogUpdateAvailableBinding.inflate(
            layoutInflater
        )
        dialog.setContentView(d.root)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        d.updateVersionBadge.text = "v${latest.versionName}"
        d.updateMessage.text =
            getString(R.string.update_available_msg, latest.versionName)
        d.updateInstallBtn.setOnClickListener {
            dialog.dismiss()
            startUpdate(latest)
        }
        d.updateLaterBtn.setOnClickListener { dialog.dismiss() }
        dialog.show()
        sizeUpdateDialog(dialog)
    }

    /** v1.0.16 (update-dialog width fix, reported 2026-11-28 19:27): a plain
     *  android.app.Dialog has a WRAP_CONTENT window — it never gets an
     *  explicit width, so on some devices (the coach's 720px Android 9
     *  phone) the window measures the custom content at a near-zero width
     *  and the dialog collapses into a tall narrow pill with its text
     *  wrapping one letter per line. Give the window an explicit width —
     *  90% of the screen, height WRAP_CONTENT — so the centred card always
     *  renders at a readable width (648px on a 720px-wide screen). Must be
     *  called AFTER show(), when the window exists. Same fix for both
     *  update dialogs (available + downloading). */
    private fun sizeUpdateDialog(dialog: android.app.Dialog) {
        val width = (resources.displayMetrics.widthPixels * 0.9f).toInt()
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun startUpdate(release: ReleaseInfo) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingRelease = release
            Toast.makeText(
                this,
                getString(R.string.update_allow_install),
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
            return
        }
        downloadAndInstall(release)
    }

    private fun downloadAndInstall(release: ReleaseInfo) {
        if (updateInProgress) return
        updateInProgress = true
        UpdateChecker.resetDownloadCancel()
        // v1.0.15: the download is shown in a Zeno-identity centred dialog
        // (approved mockup 3): circular gradient progress ring with the
        // percentage in the middle, downloaded / total sizes, "Annuler".
        val dialog = android.app.Dialog(this)
        val d = com.musicplayer.app.databinding.DialogUpdateDownloadingBinding.inflate(
            layoutInflater
        )
        dialog.setContentView(d.root)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        d.downloadCancelBtn.setOnClickListener {
            UpdateChecker.cancelDownload()
            // The download loop notices the flag, drops the partial file
            // and returns null; the coroutine below then ends silently.
            dialog.dismiss()
        }
        dialog.show()
        sizeUpdateDialog(dialog)
        fun formatMo(bytes: Long): String =
            String.format(java.util.Locale.FRANCE, "%.1f Mo", bytes / 1_000_000.0)
        lifecycleScope.launch {
            val file = UpdateChecker.downloadApk(
                this@MainActivity, release.apkUrl
            ) { downloaded, total ->
                runOnUiThread {
                    val percent = if (total > 0) {
                        ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                    } else {
                        0
                    }
                    d.downloadRing.progress = percent
                    d.downloadPercent.text = "$percent%"
                    d.downloadSizes.text = if (total > 0) {
                        "${formatMo(downloaded)} / ${formatMo(total)}"
                    } else {
                        formatMo(downloaded)
                    }
                }
            }
            dialog.dismiss()
            updateInProgress = false
            if (file == null) {
                // A user cancellation stays silent (no failure toast, no
                // error report); a real failure is reported as before.
                if (UpdateChecker.downloadCancelled) return@launch
                ErrorReporter.log(
                    ErrorReporter.TYPE_UPDATE,
                    "Update download failed for ${release.tag}"
                )
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.update_download_failed),
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            if (!UpdateChecker.installApk(this@MainActivity, file)) {
                ErrorReporter.log(
                    ErrorReporter.TYPE_UPDATE,
                    "Update install failed for ${release.tag}"
                )
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.update_install_failed),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
