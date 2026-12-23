package echo.music.iad1tya.viewmodels

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.music.innertube.YouTube
import com.music.innertube.models.AlbumItem
import com.music.innertube.models.Artist
import com.music.innertube.models.BrowseEndpoint
import com.music.innertube.models.PlaylistItem
import com.music.innertube.models.SongItem
import com.music.innertube.models.WatchEndpoint
import com.music.innertube.models.YTItem
import com.music.innertube.models.filterExplicit
import com.music.innertube.models.filterPodcasts
import com.music.innertube.models.filterVideoSongs
import com.music.innertube.models.filterYoutubeShorts
import com.music.innertube.pages.ExplorePage
import com.music.innertube.pages.HomePage
import com.music.innertube.utils.completed
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import echo.music.iad1tya.R
import echo.music.iad1tya.constants.BlockedArtistsKey
import echo.music.iad1tya.constants.DataSyncIdKey
import echo.music.iad1tya.constants.DislikedSongsKey
import echo.music.iad1tya.constants.HideExplicitKey
import echo.music.iad1tya.constants.HideVideoSongsKey
import echo.music.iad1tya.constants.HideYoutubeShortsKey
import echo.music.iad1tya.constants.InnerTubeCookieKey
import echo.music.iad1tya.constants.QuickPicks
import echo.music.iad1tya.constants.QuickPicksKey
import echo.music.iad1tya.constants.ShowHomeCommunityKey
import echo.music.iad1tya.constants.ShowHomeHeroCarouselKey
import echo.music.iad1tya.constants.SongSortType
import echo.music.iad1tya.db.MusicDatabase
import echo.music.iad1tya.db.entities.Album
import echo.music.iad1tya.db.entities.LocalItem
import echo.music.iad1tya.db.entities.Song
import echo.music.iad1tya.db.entities.SpeedDialItem
import echo.music.iad1tya.extensions.filterVideoSongs
import echo.music.iad1tya.extensions.toEnum
import echo.music.iad1tya.models.SimilarRecommendation
import echo.music.iad1tya.playback.AutoHomeSnapshotStore
import echo.music.iad1tya.utils.PodcastProgress
import echo.music.iad1tya.utils.SyncUtils
import echo.music.iad1tya.utils.dataStore
import echo.music.iad1tya.utils.filterQuickPickSongs
import echo.music.iad1tya.utils.get
import echo.music.iad1tya.utils.reportException
import echo.music.iad1tya.utils.selectHeroCarouselSongs
import echo.music.iad1tya.utils.toCarouselSong
import java.security.MessageDigest
import javax.inject.Inject
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

data class DailyDiscoverItem(
  val seed: Song,
  val recommendation: YTItem,
  val relatedEndpoint: BrowseEndpoint?,
)

data class CommunityPlaylistItem(val playlist: PlaylistItem, val songs: List<SongItem>)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class HomeViewModel
@Inject
constructor(
  @ApplicationContext val context: Context,
  val database: MusicDatabase,
  val syncUtils: SyncUtils,
) : ViewModel() {
  val isRefreshing = MutableStateFlow(false)
  val isLoading = MutableStateFlow(false)

  /** Set when the critical Home fetch fails and there is no content to show; UI offers Retry. */
  val homeLoadError = MutableStateFlow<String?>(null)

  private var secondaryJob: Job? = null

  // Last good Home shelves on disk (own file, not the Android Auto snapshot), so a slow or
  // offline start shows previous content at once instead of a blank spinner.
  private val homeSnapshotStore by lazy { AutoHomeSnapshotStore(context, HOME_SNAPSHOT_FILE) }
  val isRandomizing = MutableStateFlow(false)

  private val quickPicksEnum =
    context.dataStore.data
      .map {
        (try {
            it[QuickPicksKey]
          } catch (e: Exception) {
            null
          })
          .toEnum(QuickPicks.QUICK_PICKS)
      }
      .distinctUntilChanged()

  private val quickPicksSource = MutableStateFlow<List<Song>?>(null)
  val dailyDiscover = MutableStateFlow<List<DailyDiscoverItem>?>(null)
  val forgottenFavorites = MutableStateFlow<List<Song>?>(null)
  val keepListening = MutableStateFlow<List<LocalItem>?>(null)
  val similarRecommendations = MutableStateFlow<List<SimilarRecommendation>?>(null)
  val accountPlaylists = MutableStateFlow<List<PlaylistItem>?>(null)
  val homePage = MutableStateFlow<HomePage?>(null)
  val explorePage = MutableStateFlow<ExplorePage?>(null)
  val communityPlaylists = MutableStateFlow<List<CommunityPlaylistItem>?>(null)
  val selectedChip = MutableStateFlow<HomePage.Chip?>(null)
  private val previousHomePage = MutableStateFlow<HomePage?>(null)

  private val carouselAccountSongs = MutableStateFlow<List<SongItem>>(emptyList())
  private val accountPlaylistMutex = Mutex()
  private val carouselRadioSongs = MutableStateFlow<List<SongItem>>(emptyList())
  private val carouselShuffleSeed = MutableStateFlow(Random.nextInt())
  private val carouselLibrary =
    combine(database.carouselLibrarySongs(), carouselAccountSongs, carouselShuffleSeed) {
      local,
      account,
      seed ->
      local.map { it.toCarouselSong() }.shuffled(Random(seed)) to account.shuffled(Random(seed))
    }
  private val carouselFilters =
    combine(context.dataStore.data, database.hiddenFromQuickPicksSongIds()) { preferences, hidden ->
      preferences to hidden.toSet()
    }
  val quickPicks: StateFlow<List<Song>?> =
    combine(quickPicksSource, carouselFilters) { songs, filters ->
        val (preferences, hidden) = filters
        val disliked =
          preferences[DislikedSongsKey].orEmpty().map { it.substringBefore("||") }.toSet()
        songs?.let {
          filterQuickPickSongs(
            it,
            hidden + disliked,
            preferences[BlockedArtistsKey].orEmpty(),
            preferences[HideExplicitKey] ?: false,
            preferences[HideVideoSongsKey] ?: false,
          )
        }
      }
      .stateIn(viewModelScope, SharingStarted.Eagerly, null)
  private val carouselRecommendations =
    combine(carouselRadioSongs, similarRecommendations, dailyDiscover, homePage) {
      radio,
      similar,
      discover,
      home ->
      (radio +
          similar.orEmpty().flatMap { it.items }.filterIsInstance<SongItem>() +
          discover.orEmpty().mapNotNull { it.recommendation as? SongItem } +
          home?.sections.orEmpty().flatMap { it.items }.filterIsInstance<SongItem>())
        .distinctBy { it.id }
    }

  val heroSongs: StateFlow<List<SongItem>> =
    combine(
        database.recentlyPlayedSongs(),
        carouselLibrary,
        carouselRecommendations,
        carouselFilters,
      ) { recent, library, recommendations, filters ->
        val (preferences, hidden) = filters
        val disliked =
          preferences[DislikedSongsKey].orEmpty().map { it.substringBefore("||") }.toSet()
        selectHeroCarouselSongs(
          recentlyPlayed = recent.map { it.toCarouselSong() },
          library = library.first,
          account = library.second,
          excludedSongIds = hidden + disliked,
          blockedArtists = preferences[BlockedArtistsKey] ?: emptySet(),
          recommendations = recommendations,
          hideExplicit = preferences[HideExplicitKey] ?: false,
          hideVideoSongs = preferences[HideVideoSongsKey] ?: false,
        )
      }
      .flowOn(Dispatchers.IO)
      .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

  val aiRecommendedPlaylist =
    database
      .playlistsByNameAsc()
      .map { playlists -> playlists.find { it.playlist.name == "From your taste by KD Music" || it.playlist.name == "From your taste by Echo Music" } }
      .flatMapLatest { playlist ->
        if (playlist != null && playlist.songCount > 0) {
          database.playlistSongs(playlist.playlist.id).map { playlistSongs ->
            playlist to playlistSongs.map { it.song }
          }
        } else {
          flowOf(null)
        }
      }
      .stateIn(viewModelScope, SharingStarted.Lazily, null)

  val allLocalItems = MutableStateFlow<List<LocalItem>>(emptyList())
  val allYtItems = MutableStateFlow<List<YTItem>>(emptyList())

  val speedDialItems: StateFlow<List<YTItem>> =
    combine(database.speedDialDao.getAll(), keepListening, quickPicks) {
        pinned,
        keepListening,
        quick ->
        val pinnedItems = pinned.map { it.toYTItem() }
        val filled = pinnedItems.toMutableList()
        val targetSize = 27

        if (filled.size < targetSize) {

          keepListening?.let { k ->
            val needed = targetSize - filled.size
            val available =
              k.filter { item -> filled.none { p -> p.id == item.id } }
                .mapNotNull { item ->
                  when (item) {
                    is Song ->
                      SongItem(
                        id = item.id,
                        title = item.title,
                        artists = item.artists.map { Artist(name = it.name, id = it.id) },
                        thumbnail = item.thumbnailUrl ?: "",
                        explicit = false,
                      )
                    is Album ->
                      AlbumItem(
                        browseId = item.id,
                        playlistId = item.album.playlistId ?: "",
                        title = item.title,
                        artists = item.artists.map { Artist(name = it.name, id = it.id) },
                        year = item.album.year,
                        thumbnail = item.thumbnailUrl ?: "",
                      )
                    else -> null
                  }
                }
            filled.addAll(available.take(needed))
          }
        }

        if (filled.size < targetSize) {

          quick?.let { q ->
            val needed = targetSize - filled.size
            val available =
              q.filter { song -> filled.none { p -> p.id == song.id } }
                .map { song ->
                  SongItem(
                    id = song.id,
                    title = song.title,
                    artists = song.artists.map { Artist(name = it.name, id = it.id) },
                    thumbnail = song.thumbnailUrl ?: "",
                    explicit = false,
                  )
                }
            filled.addAll(available.take(needed))
          }
        }

        filled.take(targetSize)
      }
      .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

  suspend fun getRandomItem(): YTItem? {
    try {
      isRandomizing.value = true

      kotlinx.coroutines.delay(1000)

      val userSongs = mutableListOf<YTItem>()
      val otherSources = mutableListOf<YTItem>()

      quickPicks.value?.let { songs ->
        userSongs.addAll(
          songs.map { song ->
            SongItem(
              id = song.id,
              title = song.title,
              artists = song.artists.map { Artist(name = it.name, id = it.id) },
              thumbnail = song.thumbnailUrl ?: "",
              explicit = false,
            )
          },
        )
      }

      keepListening.value?.let { items ->
        items.forEach { item ->
          when (item) {
            is Song ->
              userSongs.add(
                SongItem(
                  id = item.id,
                  title = item.title,
                  artists = item.artists.map { Artist(name = it.name, id = it.id) },
                  thumbnail = item.thumbnailUrl ?: "",
                  explicit = false,
                ),
              )
            is Album ->
              otherSources.add(
                AlbumItem(
                  browseId = item.id,
                  playlistId = item.album.playlistId ?: "",
                  title = item.title,
                  artists = item.artists.map { Artist(name = it.name, id = it.id) },
                  year = item.album.year,
                  thumbnail = item.thumbnailUrl ?: "",
                ),
              )
            else -> {}
          }
        }
      }

      otherSources.addAll(allYtItems.value)

      val item =
        if (userSongs.isNotEmpty() && (otherSources.isEmpty() || Random.nextFloat() < 0.8f)) {
          userSongs.distinctBy { it.id }.shuffled().firstOrNull()
        } else {
          otherSources.distinctBy { it.id }.shuffled().firstOrNull()
        } ?: userSongs.firstOrNull() ?: otherSources.firstOrNull()

      return item
    } finally {
      isRandomizing.value = false
    }
  }

  val accountName = MutableStateFlow("Guest")

  /**
   * YouTube Music's "Listen again", recognized in any language by the account's name it carries
   * above its title. It is left out of Home: it mostly held podcast episodes, which Home keeps
   * apart, so it showed one or two songs.
   */
  private fun isListenAgain(section: com.music.innertube.pages.HomePage.Section): Boolean {
    val label = section.label?.trim().orEmpty()
    if (label.isEmpty()) return false
    val name = context.dataStore.get(echo.music.iad1tya.constants.AccountNameKey, "").trim()
    return name.isNotEmpty() && label.equals(name, ignoreCase = true)
  }

  val accountImageUrl = MutableStateFlow<String?>(null)

  fun togglePin(item: YTItem) {
    viewModelScope.launch(Dispatchers.IO) {
      val speedDialItem = SpeedDialItem.fromYTItem(item)
      val isPinned = database.speedDialDao.isPinned(speedDialItem.id).first()
      if (isPinned) {
        database.speedDialDao.delete(speedDialItem.id)
      } else {
        database.speedDialDao.insert(speedDialItem)
      }
    }
  }

  /**
   * Slow or metered link: mobile data (or metered Wi-Fi), or a downstream estimate under
   * 500 kbps. On such links Home loads fewer recommendation seeds; unmetered Wi-Fi keeps the
   * previous behaviour.
   */
  private fun isSlowOrMetered(): Boolean =
    runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        if (cm.isActiveNetworkMetered) return true
        val downstream =
          cm.getNetworkCapabilities(cm.activeNetwork)?.linkDownstreamBandwidthKbps ?: 0
        downstream in 1 until 500
      }
      .getOrDefault(false)

  /** Same account tag the Auto snapshot uses, so one account's shelves never reach another. */
  private fun homeAccountKey(): String =
    MessageDigest.getInstance("SHA-256")
      .digest(context.dataStore.get(DataSyncIdKey, "").toByteArray())
      .joinToString("") { "%02x".format(it) }

  private fun loadHomeSnapshot() {
    if (homePage.value != null) return
    val hideExplicit = context.dataStore.get(HideExplicitKey, false)
    val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
    val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, false)
    val snapshot = runCatching { homeSnapshotStore.load(homeAccountKey()) }.getOrNull() ?: return
    val sections =
      snapshot.sections
        .filterNot { it.isStationListenTogether || isListenAgain(it) }
        .mapNotNull { section ->
          val items =
            section.items
              .filterPodcasts()
              .filterExplicit(hideExplicit)
              .filterVideoSongs(hideVideoSongs)
              .filterYoutubeShorts(hideYoutubeShorts)
          if (items.isEmpty()) null else section.copy(items = items)
        }
    if (sections.isNotEmpty()) {
      homePage.value = HomePage(chips = null, sections = sections)
    }
  }

  private fun saveHomeSnapshot(page: HomePage) {
    if (page.sections.isEmpty()) return
    runCatching {
      val now = System.currentTimeMillis()
      homeSnapshotStore.save(
        account = homeAccountKey(),
        sections = page.sections,
        keyOf = { Uri.encode(it.title.trim()) },
        lastSeenMs = page.sections.associate { Uri.encode(it.title.trim()) to now },
      )
    }
  }

  private suspend fun getDailyDiscover(seedLimit: Int = 5) {
    val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
    val likedSongs = database.likedSongsByCreateDateAsc().first()
    if (likedSongs.isEmpty()) return

    val seeds = likedSongs.shuffled().distinctBy { it.id }.take(seedLimit)

    val items = java.util.Collections.synchronizedList(mutableListOf<DailyDiscoverItem>())

    // Secondary shelf: at most 2 seeds on the wire at once, each capped, so it can never
    // starve the critical Home fetch or playback on a slow link.
    val semaphore = Semaphore(2)
    kotlinx.coroutines.coroutineScope {
      seeds
        .map { seed ->
          launch(Dispatchers.IO) {
            semaphore.withPermit {
              withTimeoutOrNull(SECONDARY_ITEM_TIMEOUT_MS) {
                val endpoint =
                  YouTube.next(WatchEndpoint(videoId = seed.id)).getOrNull()?.relatedEndpoint
                if (endpoint != null) {
                  YouTube.related(endpoint).onSuccess { page ->
                    val recommendations =
                      page.songs
                        .filter { item ->
                          if (hideVideoSongs && item.isVideoSong) return@filter false
                          if (item.explicit) return@filter false
                          true
                        }
                        .shuffled()

                    val recommendation = recommendations.firstOrNull { rec -> rec.id != seed.id }

                    if (recommendation != null) {
                      items.add(
                        DailyDiscoverItem(
                          seed = seed,
                          recommendation = recommendation,
                          relatedEndpoint = endpoint,
                        ),
                      )
                    }
                  }
                }
              }
            }
          }
        }
        .forEach { it.join() }
    }

    if (items.isNotEmpty()) {
      dailyDiscover.value = items.toList().distinctBy { it.recommendation.id }.shuffled()
    }
  }

  private suspend fun getQuickPicks(includeNetwork: Boolean = true) {
    val preferences = context.dataStore.data.first()
    val hideVideoSongs = preferences[HideVideoSongsKey] ?: false
    val hidden = database.hiddenFromQuickPicksSongIds().first().toSet()
    fun List<Song>.eligible() =
      filterQuickPickSongs(
        this,
        hidden,
        preferences[BlockedArtistsKey].orEmpty(),
        preferences[HideExplicitKey] ?: false,
        hideVideoSongs,
      )
    when (quickPicksEnum.first()) {
      QuickPicks.QUICK_PICKS -> {
        val relatedSongs = database.quickPicks().first().eligible()
        val forgotten = database.forgottenFavorites().first().eligible().take(8)

        val recentSong = database.events().first().firstOrNull()?.song
        val ytSimilarSongs = mutableListOf<Song>()

        if (includeNetwork && recentSong != null) {
          // Local phase runs before the critical Home fetch: cap this network detour so a
          // slow link cannot hold Home hostage; quick picks still fill from local songs.
          withTimeoutOrNull(SECONDARY_ITEM_TIMEOUT_MS) {
            val endpoint =
              YouTube.next(WatchEndpoint(videoId = recentSong.id)).getOrNull()?.relatedEndpoint
            if (endpoint != null) {
              YouTube.related(endpoint).onSuccess { page ->
                page.songs.take(10).forEach { ytSong ->
                  database.song(ytSong.id).first()?.let { localSong ->
                    if (!hideVideoSongs || !localSong.song.isVideo) {
                      ytSimilarSongs.add(localSong)
                    }
                  }
                }
              }
            }
          }
        }

        val combined = (relatedSongs + forgotten + ytSimilarSongs).eligible().shuffled().take(20)

        quickPicksSource.value =
          combined
            .ifEmpty { relatedSongs.shuffled().take(20) }
            .ifEmpty {
              database.songs(SongSortType.CREATE_DATE, true).first().eligible().shuffled().take(20)
            }
      }
      QuickPicks.LAST_LISTEN -> {
        val song = database.events().first().firstOrNull()?.song
        if (song != null && database.hasRelatedSongs(song.id)) {
          quickPicksSource.value =
            database.getRelatedSongs(song.id).first().eligible().shuffled().take(20)
        } else {
          val fallbackSongs = database.quickPicks().first().eligible()
          quickPicksSource.value =
            fallbackSongs.shuffled().take(20).ifEmpty {
              database.songs(SongSortType.CREATE_DATE, true).first().eligible().shuffled().take(20)
            }
        }
      }
    }
  }

  private suspend fun getCommunityPlaylists(reducedSeeds: Boolean = false) {
    val fromTimeStamp = System.currentTimeMillis() - 86400000L * 7 * 4
    val artistSeeds =
      database
        .mostPlayedArtists(fromTimeStamp, limit = 10)
        .first()
        .filter { it.artist.isYouTubeArtist }
        .shuffled()
        .take(if (reducedSeeds) 2 else 3)
    val songSeeds =
      database
        .mostPlayedSongs(fromTimeStamp, limit = 5)
        .first()
        .shuffled()
        .take(if (reducedSeeds) 1 else 2)

    val candidatePlaylists = java.util.Collections.synchronizedList(mutableListOf<PlaylistItem>())
    val semaphore = Semaphore(2)

    kotlinx.coroutines.coroutineScope {
      artistSeeds.forEach { seed ->
        launch(Dispatchers.IO) {
          semaphore.withPermit {
            withTimeoutOrNull(SECONDARY_ITEM_TIMEOUT_MS) {
              YouTube.artist(seed.id).onSuccess { page ->
                page.sections.forEach { section ->
                  section.items.filterIsInstance<PlaylistItem>().forEach { playlist ->
                    if (
                      playlist.author?.name != "YouTube Music" &&
                        playlist.author?.name != "YouTube" &&
                        playlist.author?.name != "Playlist" &&
                        playlist.author?.name != seed.artist.name &&
                        !playlist.id.startsWith("RD") &&
                        !playlist.id.startsWith("OLAK")
                    ) {
                      candidatePlaylists.add(playlist)
                    }
                  }
                }
              }
            }
          }
        }
      }

      songSeeds.forEach { seed ->
        launch(Dispatchers.IO) {
          semaphore.withPermit {
            withTimeoutOrNull(SECONDARY_ITEM_TIMEOUT_MS) {
              val endpoint =
                YouTube.next(WatchEndpoint(videoId = seed.id)).getOrNull()?.relatedEndpoint
              if (endpoint != null) {
                YouTube.related(endpoint).onSuccess { page ->
                  page.playlists.forEach { playlist ->
                    if (
                      playlist.author?.name != "YouTube Music" &&
                        playlist.author?.name != "YouTube" &&
                        playlist.author?.name != "Playlist" &&
                        !playlist.id.startsWith("RD") &&
                        !playlist.id.startsWith("OLAK")
                    ) {
                      candidatePlaylists.add(playlist)
                    }
                  }
                }
              }
            }
          }
        }
      }
    }

    val uniqueCandidates =
      candidatePlaylists.distinctBy { it.id }.shuffled().take(if (reducedSeeds) 3 else 5)

    val playlists = java.util.Collections.synchronizedList(mutableListOf<CommunityPlaylistItem>())

    kotlinx.coroutines.coroutineScope {
      uniqueCandidates
        .map { playlist ->
          launch(Dispatchers.IO) {
            semaphore.withPermit {
              withTimeoutOrNull(SECONDARY_ITEM_TIMEOUT_MS) {
                YouTube.playlist(playlist.id).onSuccess { page ->
                  val songs = page.songs.take(10)
                  if (songs.isNotEmpty()) {
                    val songCountText = page.playlist.songCountText ?: playlist.songCountText
                    val updatedPlaylist = playlist.copy(songCountText = songCountText)
                    playlists.add(CommunityPlaylistItem(updatedPlaylist, songs))
                  }
                }
              }
            }
          }
        }
        .forEach { it.join() }
    }

    if (playlists.isNotEmpty()) {
      communityPlaylists.value = playlists.shuffled()
    }
  }

  private suspend fun loadLocalDataPhase() {
    val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)

    // Previous Home shelves first, before any network work, so the screen is never blank.
    loadHomeSnapshot()

    // Local songs only here: the network part runs as a secondary shelf after Home,
    // so it can no longer delay the critical Home fetch on a slow link.
    getQuickPicks(includeNetwork = false)

    forgottenFavorites.value =
      database.forgottenFavorites().first().filterVideoSongs(hideVideoSongs).shuffled().take(20)

    val fromTimeStamp = System.currentTimeMillis() - 86400000L * 7 * 2
    val keepListeningSongs =
      database
        .mostPlayedSongs(fromTimeStamp, limit = 15, offset = 5)
        .first()
        .filterVideoSongs(hideVideoSongs)
        .shuffled()
        .take(10)
    val keepListeningAlbums =
      database
        .mostPlayedAlbums(fromTimeStamp, limit = 8, offset = 2)
        .first()
        .filter { it.album.thumbnailUrl != null }
        .shuffled()
        .take(5)
    val keepListeningArtists =
      database
        .mostPlayedArtists(fromTimeStamp)
        .first()
        .filter { it.artist.isYouTubeArtist && it.artist.thumbnailUrl != null }
        .shuffled()
        .take(5)
    keepListening.value =
      (keepListeningSongs + keepListeningAlbums + keepListeningArtists).shuffled()

    allLocalItems.value =
      (quickPicks.value.orEmpty() +
          forgottenFavorites.value.orEmpty() +
          keepListening.value.orEmpty())
        .filter { it is Song || it is Album }
  }

  private suspend fun loadSimilarRecommendations(reducedSeeds: Boolean = false) {
    val hideExplicit = context.dataStore.get(HideExplicitKey, false)
    val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
    val fromTimeStamp = System.currentTimeMillis() - 86400000L * 7 * 2

    // Secondary shelf: cap concurrent seed requests and each seed's time, and use fewer
    // seeds on slow/metered links (2 artists + 1 song + 1 album instead of 4 + 3 + 2).
    val semaphore = Semaphore(2)
    coroutineScope {
      val artistDeferreds =
        database
          .mostPlayedArtists(fromTimeStamp, limit = 15)
          .first()
          .filter { it.artist.isYouTubeArtist }
          .shuffled()
          .take(if (reducedSeeds) 2 else 4)
          .map { artist ->
            async(Dispatchers.IO) {
              semaphore.withPermit {
                withTimeoutOrNull(SECONDARY_ITEM_TIMEOUT_MS) {
                  val items = mutableListOf<YTItem>()
                  YouTube.artist(artist.id).onSuccess { page ->
                    page.sections.takeLast(3).forEach { section -> items += section.items }
                  }
                  val picked =
                    items
                      .distinctBy { item -> item.id }
                      .filterExplicit(hideExplicit)
                      .filterVideoSongs(hideVideoSongs)
                      .shuffled()
                      .take(12)
                  if (picked.isEmpty()) null
                  else SimilarRecommendation(title = artist, items = picked)
                }
              }
            }
          }

      val songDeferreds =
        database
          .mostPlayedSongs(fromTimeStamp, limit = 15)
          .first()
          .filter { it.album != null }
          .shuffled()
          .take(if (reducedSeeds) 1 else 3)
          .map { song ->
            async(Dispatchers.IO) {
              semaphore.withPermit {
                withTimeoutOrNull(SECONDARY_ITEM_TIMEOUT_MS) {
                  val endpoint =
                    YouTube.next(WatchEndpoint(videoId = song.id)).getOrNull()?.relatedEndpoint
                  val page = endpoint?.let { YouTube.related(it).getOrNull() }
                  if (page == null) {
                    null
                  } else {
                    val picked =
                      (page.songs.shuffled().take(10) +
                          page.albums.shuffled().take(5) +
                          page.artists.shuffled().take(3) +
                          page.playlists.shuffled().take(3))
                        .distinctBy { it.id }
                        .filterExplicit(hideExplicit)
                        .filterVideoSongs(hideVideoSongs)
                        .shuffled()
                    if (picked.isEmpty()) null
                    else SimilarRecommendation(title = song, items = picked)
                  }
                }
              }
            }
          }

      val albumDeferreds =
        database
          .mostPlayedAlbums(fromTimeStamp, limit = 10)
          .first()
          .filter { it.album.thumbnailUrl != null }
          .shuffled()
          .take(if (reducedSeeds) 1 else 2)
          .map { album ->
            async(Dispatchers.IO) {
              semaphore.withPermit {
                withTimeoutOrNull(SECONDARY_ITEM_TIMEOUT_MS) {
                  val items = mutableListOf<YTItem>()
                  YouTube.album(album.id).onSuccess { page ->
                    page.otherVersions.let { items += it }
                  }
                  album.artists.firstOrNull()?.id?.let { artistId ->
                    YouTube.artist(artistId).onSuccess { page ->
                      page.sections.lastOrNull()?.items?.let { items += it }
                    }
                  }
                  val picked =
                    items
                      .distinctBy { it.id }
                      .filterExplicit(hideExplicit)
                      .filterVideoSongs(hideVideoSongs)
                      .shuffled()
                      .take(10)
                  if (picked.isEmpty()) null
                  else SimilarRecommendation(title = album, items = picked)
                }
              }
            }
          }

      val results = (artistDeferreds + songDeferreds + albumDeferreds).awaitAll()
      val picked = results.filterNotNull().shuffled()
      if (picked.isNotEmpty()) {
        similarRecommendations.value = picked
      }
    }
  }

  /**
   * Critical phase only: Home + Explore in parallel, each capped at [CRITICAL_TIMEOUT_MS].
   * The loading spinner clears as soon as these settle; every other shelf is secondary and
   * loads afterwards in the background (see [loadSecondaryShelves]), so a slow link no
   * longer waits on ~30 recommendation calls before showing anything.
   */
  private suspend fun loadNetworkDataPhase() {
    val hideExplicit = context.dataStore.get(HideExplicitKey, false)
    val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
    val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, false)
    val slowOrMetered = isSlowOrMetered()

    var homeFailed = false
    coroutineScope {
      val homeDeferred = async(Dispatchers.IO) {
        withTimeoutOrNull(CRITICAL_TIMEOUT_MS) { YouTube.home() }
      }
      // Detached from this coroutineScope so it cannot hold Home/secondary shelves.
      val exploreDeferred = viewModelScope.async(Dispatchers.IO) {
        withTimeoutOrNull(CRITICAL_TIMEOUT_MS) { YouTube.explore() }
      }

      val homeResult = homeDeferred.await()
      if (homeResult == null) {
        homeFailed = true
      } else {
        homeResult
          .onSuccess { page ->
            val filtered =
              page.copy(
                sections =
                  page.sections
                    .filterNot { it.isStationListenTogether || isListenAgain(it) }
                    .mapNotNull { section ->
                      // Podcasts have their own chip; keep the music Home free of them.
                      val filteredItems =
                        section.items
                          .filterPodcasts()
                          .filterExplicit(hideExplicit)
                          .filterVideoSongs(hideVideoSongs)
                          .filterYoutubeShorts(hideYoutubeShorts)
                      if (filteredItems.isEmpty()) null else section.copy(items = filteredItems)
                    },
              )
            homePage.value = filtered
            homeLoadError.value = null
            saveHomeSnapshot(filtered)
          }
          .onFailure {
            homeFailed = true
            reportException(it)
          }
      }

      // Home is on screen: clear loading and start playback prewarm now.
      // Explore keeps loading in the background instead of holding the spinner.
      isLoading.value = false
      echo.music.iad1tya.utils.InnerTubeXResolver.onHomeLoaded()
      viewModelScope.launch(Dispatchers.IO) {
        exploreDeferred
          .await()
          ?.onSuccess { page ->
            explorePage.value =
              page.copy(newReleaseAlbums = page.newReleaseAlbums.filterExplicit(hideExplicit))
          }
          ?.onFailure { reportException(it) }
      }
    }

    if (homeFailed && homePage.value?.sections.isNullOrEmpty()) {
      homeLoadError.value = context.getString(R.string.home_load_failed)
    }

    updateAllYtItems()
    loadSecondaryShelves(slowOrMetered)
  }

  private fun updateAllYtItems() {
    allYtItems.value =
      similarRecommendations.value?.flatMap { it.items }.orEmpty() +
        homePage.value?.sections?.flatMap { it.items }.orEmpty()
  }

  /**
   * Secondary shelves after the critical Home fetch: at most 2 shelves at a time, in
   * priority order, each shelf internally capped at 2 concurrent seed requests with
   * per-item timeouts and fewer seeds on slow/metered links. A new load/refresh cancels
   * the previous round instead of stacking another ~30 calls on top of it.
   */
  private fun loadSecondaryShelves(slowOrMetered: Boolean) {
    secondaryJob?.cancel()
    secondaryJob =
      viewModelScope.launch(Dispatchers.IO) {
        val shelfSemaphore = Semaphore(2)
        val shelves = mutableListOf<suspend () -> Unit>()
        shelves += { getQuickPicks(includeNetwork = true) }
        if (YouTube.cookie != null) {
          shelves += { loadAccountPlaylists() }
        }
        // Optional sections only cost network calls while they are turned on.
        if (context.dataStore.get(ShowHomeHeroCarouselKey, true)) {
          shelves += { loadCarouselRadioSongs(seedLimit = if (slowOrMetered) 2 else 3) }
        }
        shelves += { getDailyDiscover(seedLimit = if (slowOrMetered) 3 else 5) }
        shelves += { loadSimilarRecommendations(reducedSeeds = slowOrMetered) }
        if (context.dataStore.get(ShowHomeCommunityKey, false)) {
          shelves += { getCommunityPlaylists(reducedSeeds = slowOrMetered) }
        }
        coroutineScope {
          shelves
            .map { shelf ->
              launch(Dispatchers.IO) {
                shelfSemaphore.withPermit {
                  runCatching { shelf() }
                    .onFailure {
                      if (it is kotlinx.coroutines.CancellationException) throw it
                      reportException(it)
                    }
                }
              }
            }
            .forEach { it.join() }
        }
        updateAllYtItems()
      }
  }

  private suspend fun load() {
    isLoading.value = true
    homeLoadError.value = null
    try {
      // Local shelves/snapshot and the critical Home fetch run together; neither
      // waits for the other. isLoading clears inside loadNetworkDataPhase as
      // soon as Home itself settles (Explore/secondary shelves continue after).
      coroutineScope {
        val local = async(Dispatchers.IO) { runCatching { loadLocalDataPhase() } }
        loadNetworkDataPhase()
        local.await()
      }
    } finally {
      isLoading.value = false
    }
  }

  private val _isLoadingMore = MutableStateFlow(false)

  fun loadMoreYouTubeItems(continuation: String?) {
    if (continuation == null || _isLoadingMore.value) return
    val hideExplicit = context.dataStore.get(HideExplicitKey, false)
    val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
    val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, false)

    viewModelScope.launch(Dispatchers.IO) {
      _isLoadingMore.value = true
      var currentContinuation = continuation
      var hasNewItems = false

      while (currentContinuation != null && !hasNewItems) {
        val nextSections = YouTube.home(currentContinuation).getOrNull() ?: break
        currentContinuation = nextSections.continuation

        val isMainHome = selectedChip.value == null
        val isPodcastChip =
          selectedChip.value?.title?.contains("podcast", ignoreCase = true) == true
        val newSections =
          (if (isMainHome) nextSections.sections
            else
              PodcastProgress.withoutContinueShelf(
                nextSections.sections,
                context.getString(R.string.continue_listening),
              ))
            .filterNot { it.isStationListenTogether || isListenAgain(it) }
            .mapNotNull { section ->
              val filteredItems =
                section.items
                  .let { items ->
                    if (isMainHome) {
                      items.filterPodcasts()
                    } else if (isPodcastChip) {
                      items.filter {
                        (it is SongItem && it.isPodcastEpisode) ||
                          (it is PlaylistItem && it.isPodcast)
                      }
                    } else {
                      items
                    }
                  }
                  .filterExplicit(hideExplicit)
                  .filterVideoSongs(hideVideoSongs)
                  .filterYoutubeShorts(hideYoutubeShorts)
              if (filteredItems.isEmpty()) null else section.copy(items = filteredItems)
            }

        if (newSections.isNotEmpty()) {
          hasNewItems = true
        }

        homePage.value =
          nextSections.copy(
            chips = homePage.value?.chips,
            continuation = currentContinuation,
            sections = homePage.value?.sections.orEmpty() + newSections,
          )
      }
      _isLoadingMore.value = false
    }
  }

  fun toggleChip(chip: HomePage.Chip?) {
    if (chip == null || chip == selectedChip.value && previousHomePage.value != null) {
      homePage.value = previousHomePage.value
      previousHomePage.value = null
      selectedChip.value = null
      return
    }

    if (selectedChip.value == null) {
      previousHomePage.value = homePage.value
    }

    viewModelScope.launch(Dispatchers.IO) { loadChip(chip) }
  }

  private suspend fun loadChip(chip: HomePage.Chip) {
    val hideExplicit = context.dataStore.get(HideExplicitKey, false)
    val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
    val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, false)
    val browseId = chip.endpoint?.browseId ?: "FEmusic_home"
    val nextSections =
      YouTube.home(browseId = browseId, params = chip.endpoint?.params).getOrNull() ?: return

    val isPodcastChip = chip.title.contains("podcast", ignoreCase = true)

    homePage.value =
      nextSections.copy(
        chips = homePage.value?.chips,
        sections =
          PodcastProgress.withoutContinueShelf(
              nextSections.sections,
              context.getString(R.string.continue_listening),
            )
            .filterNot { it.isStationListenTogether || isListenAgain(it) }
            .mapNotNull { section ->
              val filteredItems =
                section.items
                  .let { items ->
                    if (isPodcastChip) {
                      items.filter {
                        (it is SongItem && it.isPodcastEpisode) ||
                          (it is PlaylistItem && it.isPodcast)
                      }
                    } else {
                      items
                    }
                  }
                  .filterExplicit(hideExplicit)
                  .filterVideoSongs(hideVideoSongs)
                  .filterYoutubeShorts(hideYoutubeShorts)
              if (filteredItems.isEmpty()) null else section.copy(items = filteredItems)
            },
      )
    selectedChip.value = chip
  }

  private suspend fun loadAccountPlaylists() = accountPlaylistMutex.withLock {
    fetchAccountPlaylists()
  }

  private suspend fun fetchAccountPlaylists() {
    val cookie = YouTube.cookie ?: return
    val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, false)
    YouTube.library("FEmusic_liked_playlists")
      .completed()
      .onSuccess {
        if (YouTube.cookie != cookie) return@onSuccess
        accountPlaylists.value =
          it.items
            .filterIsInstance<PlaylistItem>()
            .filterNot { it.id == "SE" }
            .filterYoutubeShorts(hideYoutubeShorts)
      }
      .onFailure { reportException(it) }

    if (YouTube.cookie != cookie) return
    // The songs of the account's playlists only feed the featured carousel: with it off they
    // are not downloaded. Turning it on loads them (see the observer in init).
    if (!context.dataStore.get(ShowHomeHeroCarouselKey, true)) return
    val playlists = accountPlaylists.value.orEmpty()
    val semaphore = Semaphore(2)
    val songs = coroutineScope {
      val library = async {
        val result =
          withTimeoutOrNull(15000) {
              YouTube.library("FEmusic_liked_videos")
                .completed()
                .getOrNull()
                ?.items
                .orEmpty()
                .filterIsInstance<SongItem>()
            }
            .orEmpty()
        addCarouselAccountSongs(cookie, result)
        result
      }
      val playlistSongs =
        (listOf("LM") + playlists.map { it.id })
          .distinct()
          .filterNot { it == "SE" || (hideYoutubeShorts && it.startsWith("SS")) }
          .map { id ->
            async {
              semaphore.withPermit {
                var firstSongs = emptyList<SongItem>()
                withTimeoutOrNull(15000) {
                  val page = YouTube.playlist(id)
                  firstSongs = page.getOrNull()?.songs.orEmpty()
                  addCarouselAccountSongs(cookie, firstSongs)
                  val allSongs = page.completed().getOrNull()?.songs ?: firstSongs
                  addCarouselAccountSongs(cookie, allSongs)
                  allSongs
                } ?: firstSongs
              }
            }
          }
          .awaitAll()
      library.await() + playlistSongs.flatten()
    }
    if (YouTube.cookie == cookie) {
      carouselAccountSongs.update { current -> (current + songs).distinctBy { it.id } }
      if (
        carouselRadioSongs.value.isEmpty() &&
          songs.isNotEmpty() &&
          context.dataStore.get(ShowHomeHeroCarouselKey, true)
      ) {
        loadCarouselRadioSongs()
      }
    }
  }

  private fun addCarouselAccountSongs(cookie: String, songs: List<SongItem>) {
    if (YouTube.cookie == cookie) {
      carouselAccountSongs.update { current -> (current + songs).distinctBy { it.id } }
    }
  }

  private suspend fun loadCarouselRadioSongs(seedLimit: Int = 3) {
    val disliked =
      context.dataStore.get(DislikedSongsKey, emptySet()).map { it.substringBefore("||") }.toSet()
    val seeds =
      selectHeroCarouselSongs(
        recentlyPlayed =
          database
            .recentlyPlayedSongs()
            .first()
            .filterNot { it.song.isLocal }
            .map { it.toCarouselSong() },
        library =
          database
            .carouselLibrarySongs()
            .first()
            .filterNot { it.song.isLocal }
            .map { it.toCarouselSong() },
        account = carouselAccountSongs.value,
        excludedSongIds = database.hiddenFromQuickPicksSongIds().first().toSet() + disliked,
        blockedArtists = context.dataStore.get(BlockedArtistsKey, emptySet()),
        recommendations = emptyList(),
        hideExplicit = context.dataStore.get(HideExplicitKey, false),
        hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false),
        limit = seedLimit,
      )
    val semaphore = Semaphore(2)
    val fetched = coroutineScope {
      seeds
        .map { seed ->
          async {
            semaphore.withPermit {
              withTimeoutOrNull(SECONDARY_ITEM_TIMEOUT_MS) {
                  val next = YouTube.next(WatchEndpoint(videoId = seed.id)).getOrNull()
                  val related =
                    next?.relatedEndpoint?.let { YouTube.related(it).getOrNull()?.songs }
                  (related.orEmpty() + next?.items.orEmpty()).filterNot { it.id == seed.id }
                }
                .orEmpty()
            }
          }
        }
        .awaitAll()
        .flatten()
        .distinctBy { it.id }
    }
    if (fetched.isNotEmpty()) {
      carouselRadioSongs.value = fetched
    }
  }

  fun refresh() {
    if (isRefreshing.value) return
    carouselShuffleSeed.value = Random.nextInt()
    viewModelScope.launch(Dispatchers.IO) {
      try {
        isRefreshing.value = true
        // load() rebuilds the main Home; a selected chip keeps showing its own page.
        val chip = selectedChip.value
        load()
        if (chip != null) {
          previousHomePage.value = homePage.value
          loadChip(chip)
        }
      } finally {
        isRefreshing.value = false
      }
    }

    viewModelScope.launch(Dispatchers.IO) { syncUtils.tryAutoSync() }
  }

  init {

    // The optional sections follow their settings at once: turned on, they load without a
    // refresh of Home; turned off, their data is dropped.
    viewModelScope.launch(Dispatchers.IO) {
      context.dataStore.data
        .map { it[ShowHomeCommunityKey] ?: false }
        .distinctUntilChanged()
        .drop(1)
        .collect { enabled ->
          if (enabled) getCommunityPlaylists() else communityPlaylists.value = null
        }
    }
    viewModelScope.launch(Dispatchers.IO) {
      context.dataStore.data
        .map { it[ShowHomeHeroCarouselKey] ?: true }
        .distinctUntilChanged()
        .drop(1)
        .collect { enabled ->
          if (enabled) {
            loadAccountPlaylists()
            loadCarouselRadioSongs()
          } else {
            carouselRadioSongs.value = emptyList()
          }
        }
    }

    viewModelScope.launch(Dispatchers.IO) {
      context.dataStore.data
        .map {
          (try {
            it[InnerTubeCookieKey]
          } catch (e: Exception) {
            null
          })
        }
        .distinctUntilChanged()
        .first()

      load()
    }

    viewModelScope.launch(Dispatchers.IO) { syncUtils.tryAutoSync() }

    viewModelScope.launch(Dispatchers.IO) {
      context.dataStore.data
        .map {
          (try {
            it[InnerTubeCookieKey]
          } catch (e: Exception) {
            null
          })
        }
        .distinctUntilChanged()
        .collectLatest { cookie ->
          carouselAccountSongs.value = emptyList()
          accountPlaylists.value = null
          if (!cookie.isNullOrEmpty()) {
            YouTube.cookie = cookie
            YouTube.accountInfo()
              .onSuccess { info ->
                accountName.value = info.name
                accountImageUrl.value = info.thumbnailUrl
              }
              .onFailure { reportException(it) }
            loadAccountPlaylists()
          } else {
            YouTube.cookie = null
            accountName.value = "Guest"
            accountImageUrl.value = null
          }
        }
    }

    viewModelScope.launch(Dispatchers.IO) {
      context.dataStore.data
        .map {
          (try {
            it[HideYoutubeShortsKey]
          } catch (e: Exception) {
            null
          }) ?: false
        }
        .distinctUntilChanged()
        .collect {
          if (YouTube.cookie != null && accountPlaylists.value != null) {
            loadAccountPlaylists()
          }
        }
    }
  }

  private companion object {
    /** Cap for the critical Home/Explore fetch; spinner clears after this at the latest. */
    const val CRITICAL_TIMEOUT_MS = 15_000L

    /** Cap for one secondary seed/shelf item (daily discover, similar, carousel, community). */
    const val SECONDARY_ITEM_TIMEOUT_MS = 12_000L

    const val HOME_SNAPSHOT_FILE = "home_snapshot.json"
  }
}
