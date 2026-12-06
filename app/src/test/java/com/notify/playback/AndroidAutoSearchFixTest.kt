package com.notify.playback

import android.app.Application
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.room.Room
import com.notify.core.downloads.db.OfflineDownloadEntity
import com.notify.core.downloads.db.OfflineDownloadStatus
import com.notify.core.model.ResolvedStream
import com.notify.download.db.DownloadState
import com.notify.download.db.NotiFyDatabase
import com.notify.download.db.PlaylistEntity
import com.notify.download.db.PlaylistEntryEntity
import com.notify.download.db.PlaylistRepository
import com.notify.download.db.ResolutionState
import com.notify.download.db.TrackEntity
import com.notify.download.matcher.OnlineCatalogSearchProvider
import com.notify.download.matcher.YouTubeCandidate
import com.notify.download.stream.AudioStreamResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AndroidAutoSearchFixTest {

    private lateinit var app: Application
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var testScope: TestScope
    private lateinit var db: NotiFyDatabase
    private lateinit var mockSession: MediaLibraryService.MediaLibrarySession
    private lateinit var mockBrowser: MediaSession.ControllerInfo

    private class FakeOnlineProvider(
        private val block: suspend (String, Int) -> Result<List<YouTubeCandidate>>
    ) : OnlineCatalogSearchProvider {
        val queries = mutableListOf<String>()
        override suspend fun search(query: String, limit: Int): Result<List<YouTubeCandidate>> {
            queries.add(query)
            return block(query, limit)
        }
    }

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        app = RuntimeEnvironment.getApplication()
        testScope = TestScope(testDispatcher)
        db = Room.inMemoryDatabaseBuilder(app, NotiFyDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        NotiFyDatabase.setTestInstance(db)
        File(app.filesDir, "playback_snapshot.json").delete()

        mockSession = Mockito.mock(MediaLibraryService.MediaLibrarySession::class.java)
        mockBrowser = Mockito.mock(MediaSession.ControllerInfo::class.java)
        Mockito.`when`(mockBrowser.packageName).thenReturn("com.google.android.projection.gearhead")
    }

    @After
    fun teardown() {
        NotiFyDatabase.setTestInstance(null)
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun getRoot_advertisesSearchSupportedExtra() {
        val tree = AndroidAutoMediaTreeProvider(app, db, testDispatcher)
        val rootResult = tree.getRoot(null).get(5, TimeUnit.SECONDS)
        val extras = rootResult.params?.extras
        assertNotNull("LibraryParams extras must be present", extras)
        assertTrue(
            "SEARCH_SUPPORTED extra must be true",
            extras!!.getBoolean(AndroidAutoMediaTreeProvider.SEARCH_SUPPORTED_EXTRA, false)
        )
    }

    @Test
    fun onSearch_shortOrEmptyOrPunctuationQuery_notifiesZeroImmediately() = testScope.runTest {
        val online = FakeOnlineProvider { _, _ -> Result.success(emptyList()) }
        val coordinator = PlaybackQueueCoordinator(app, testDispatcher, testDispatcher, db, null, online)
        val mockPlayer = Mockito.mock(androidx.media3.common.Player::class.java)
        Mockito.`when`(mockPlayer.applicationLooper).thenReturn(Looper.getMainLooper())
        coordinator.attachPlayerForTesting(mockPlayer, testScope)

        for (badQuery in listOf("", "   ", "a", "!!??")) {
            val future = coordinator.onSearch(mockSession, mockBrowser, badQuery, null)
            assertEquals(LibraryResult.RESULT_SUCCESS, future.get(2, TimeUnit.SECONDS).resultCode)
            Mockito.verify(mockSession).notifySearchResultChanged(mockBrowser, badQuery, 0, null)

            val res = coordinator.onGetSearchResult(mockSession, mockBrowser, badQuery, 0, 20, null)
                .get(2, TimeUnit.SECONDS)
            assertEquals(0, res.value?.size ?: -1)
        }
        assertTrue("Online provider must not be called for invalid queries", online.queries.isEmpty())
    }

    @Test
    fun onSearch_zeroResults_notifiesCountZeroAndReturnsEmptyList() = testScope.runTest {
        val online = FakeOnlineProvider { _, _ -> Result.success(emptyList()) }
        val coordinator = PlaybackQueueCoordinator(app, testDispatcher, testDispatcher, db, null, online)
        coordinator.networkConnectedOverrideForTesting = true
        val mockPlayer = Mockito.mock(androidx.media3.common.Player::class.java)
        Mockito.`when`(mockPlayer.applicationLooper).thenReturn(Looper.getMainLooper())
        coordinator.attachPlayerForTesting(mockPlayer, testScope)

        val query = "no_such_song_xyz"
        coordinator.onSearch(mockSession, mockBrowser, query, null)
        testDispatcher.scheduler.advanceUntilIdle()

        Mockito.verify(mockSession).notifySearchResultChanged(mockBrowser, query, 0, null)
        val result = coordinator.onGetSearchResult(mockSession, mockBrowser, query, 0, 20, null)
            .get(2, TimeUnit.SECONDS)
        assertEquals(0, result.value?.size ?: -1)
    }

    @Test
    fun onSearch_localFirstAndSmartOfflineHidden_pinnedDownloadsAndPlaylistsShown() = testScope.runTest {
        // Insert a PINNED track (must appear) and a SMART_OFFLINE cached track (MUST stay hidden!)
        db.trackDao().insertTrack(TrackEntity(id = "pinned_1", title = "Sahiba", artist = "Aditya Rikhari", resolutionState = ResolutionState.MATCHED, downloadState = DownloadState.DOWNLOADED))
        db.trackDao().insertTrack(TrackEntity(id = "smart_1", title = "Sahiba Secret", artist = "Smart Artist", resolutionState = ResolutionState.MATCHED, downloadState = DownloadState.NOT_DOWNLOADED))
        db.offlineDownloadDao().upsert(
            OfflineDownloadEntity("dl_pin", "pinned_1", "YOUTUBE", "yt_pin", "u1", "k1", "PINNED", OfflineDownloadStatus.COMPLETED, 1000L)
        )
        db.offlineDownloadDao().upsert(
            OfflineDownloadEntity("dl_smart", "smart_1", "YOUTUBE", "yt_smart", "u2", "k2", "SMART_OFFLINE", OfflineDownloadStatus.COMPLETED, 1000L)
        )

        val online = FakeOnlineProvider { _, _ ->
            Result.success(
                listOf(YouTubeCandidate("yt_online_1", "Sahiba Acoustic", "Indie", 190_000L, 0L, null, null, "youtube"))
            )
        }
        val coordinator = PlaybackQueueCoordinator(app, testDispatcher, testDispatcher, db, null, online)
        coordinator.networkConnectedOverrideForTesting = true
        val mockPlayer = Mockito.mock(androidx.media3.common.Player::class.java)
        Mockito.`when`(mockPlayer.applicationLooper).thenReturn(Looper.getMainLooper())
        coordinator.attachPlayerForTesting(mockPlayer, testScope)

        val voiceQuery = "play Sahiba by Aditya Rikhari"
        coordinator.onSearch(mockSession, mockBrowser, voiceQuery, null)
        testDispatcher.scheduler.advanceUntilIdle()

        // Note: voiceQuery cleans to "Sahiba Aditya Rikhari", matching "pinned_1" locally
        // Online search runs with "Sahiba Aditya Rikhari" too
        assertEquals("Sahiba Aditya Rikhari", online.queries.firstOrNull())

        Mockito.verify(mockSession).notifySearchResultChanged(mockBrowser, voiceQuery, 2, null)
        val result = coordinator.onGetSearchResult(mockSession, mockBrowser, voiceQuery, 0, 20, null)
            .get(2, TimeUnit.SECONDS)
        val items = result.value!!
        assertEquals(2, items.size)
        assertEquals("download_pinned_1", items[0].mediaId)
        assertEquals("search_yt_online_1", items[1].mediaId)
        assertFalse("SMART_OFFLINE song must NEVER appear in search results", items.any { it.mediaId.contains("smart_1") })
        assertTrue(items.all { it.mediaMetadata.isPlayable == true && it.mediaMetadata.isBrowsable == false })
    }

    @Test
    fun onSearch_networkTimeout_fallsBackToLocalResultsAndCallsNotify() = testScope.runTest {
        db.playlistDao().insertPlaylist(PlaylistEntity(PlaylistRepository.LIKED_SONGS_PLAYLIST_ID, "Liked Songs"))
        db.trackDao().insertTrack(TrackEntity(id = "liked_tim", title = "Timeless", artist = "The Weeknd", resolutionState = ResolutionState.MATCHED, downloadState = DownloadState.NOT_DOWNLOADED))
        db.playlistDao().insertPlaylistEntries(listOf(PlaylistEntryEntity(1L, PlaylistRepository.LIKED_SONGS_PLAYLIST_ID, "liked_tim", 0)))

        val hangingOnline = FakeOnlineProvider { _, _ ->
            delay(15_000L) // Exceeds TOTAL_SEARCH_TIMEOUT_MS (6_000L)
            Result.success(listOf(YouTubeCandidate("late_vid", "Timeless Late", "Artist", 180_000L, 0L, null, null, "youtube")))
        }
        val coordinator = PlaybackQueueCoordinator(app, testDispatcher, testDispatcher, db, null, hangingOnline)
        coordinator.networkConnectedOverrideForTesting = true
        val mockPlayer = Mockito.mock(androidx.media3.common.Player::class.java)
        Mockito.`when`(mockPlayer.applicationLooper).thenReturn(Looper.getMainLooper())
        coordinator.attachPlayerForTesting(mockPlayer, testScope)

        coordinator.onSearch(mockSession, mockBrowser, "Timeless", null)
        testDispatcher.scheduler.advanceUntilIdle()

        Mockito.verify(mockSession).notifySearchResultChanged(mockBrowser, "Timeless", 1, null)
        val result = coordinator.onGetSearchResult(mockSession, mockBrowser, "Timeless", 0, 20, null)
            .get(2, TimeUnit.SECONDS)
        assertEquals(1, result.value?.size)
        assertEquals("track_liked_songs::liked_tim::0", result.value!![0].mediaId)
    }

    @Test
    fun onSearch_rapidSecondSearch_cancelsPreviousAndIgnoresStaleResult() = testScope.runTest {
        val provider = FakeOnlineProvider { q, _ ->
            if (q == "first") {
                delay(4_000L)
                Result.success(listOf(YouTubeCandidate("old_v1", "First Song", "A", 180_000L, 0L, null, null, "youtube")))
            } else {
                delay(200L)
                Result.success(listOf(YouTubeCandidate("new_v2", "Second Song", "B", 180_000L, 0L, null, null, "youtube")))
            }
        }
        val coordinator = PlaybackQueueCoordinator(app, testDispatcher, testDispatcher, db, null, provider)
        coordinator.networkConnectedOverrideForTesting = true
        val mockPlayer = Mockito.mock(androidx.media3.common.Player::class.java)
        Mockito.`when`(mockPlayer.applicationLooper).thenReturn(Looper.getMainLooper())
        coordinator.attachPlayerForTesting(mockPlayer, testScope)

        coordinator.onSearch(mockSession, mockBrowser, "first", null)
        testDispatcher.scheduler.advanceTimeBy(100L)
        coordinator.onSearch(mockSession, mockBrowser, "second", null)
        testDispatcher.scheduler.advanceUntilIdle()

        Mockito.verify(mockSession, Mockito.never()).notifySearchResultChanged(Mockito.eq(mockBrowser), Mockito.eq("first"), Mockito.anyInt(), Mockito.any())
        Mockito.verify(mockSession).notifySearchResultChanged(mockBrowser, "second", 1, null)

        val secondItems = coordinator.onGetSearchResult(mockSession, mockBrowser, "second", 0, 20, null).get(2, TimeUnit.SECONDS).value!!
        assertEquals(1, secondItems.size)
        assertEquals("search_new_v2", secondItems[0].mediaId)
    }

    @Test
    fun onSetMediaItems_forSearchItem_resolvesExactYouTubeVideoId() = testScope.runTest {
        val online = FakeOnlineProvider { _, _ ->
            Result.success(listOf(YouTubeCandidate("dQw4w9WgXcQ", "Never Gonna Give You Up", "Rick Astley", 213_000L, 0L, null, null, "youtube")))
        }
        val resolvedUrls = mutableListOf<String>()
        val fakeResolver = object : AudioStreamResolver {
            override suspend fun resolveStream(canonicalYoutubeUrl: String): Result<ResolvedStream> {
                resolvedUrls.add(canonicalYoutubeUrl)
                return Result.success(ResolvedStream(streamUrl = "https://cdn.example/rick.mp4", formatId = "140", videoId = "dQw4w9WgXcQ"))
            }
        }
        val coordinator = PlaybackQueueCoordinator(app, testDispatcher, testDispatcher, db, fakeResolver, online)
        coordinator.networkConnectedOverrideForTesting = true
        val mockPlayer = Mockito.mock(androidx.media3.common.Player::class.java)
        Mockito.`when`(mockPlayer.applicationLooper).thenReturn(Looper.getMainLooper())
        coordinator.attachPlayerForTesting(mockPlayer, testScope)

        coordinator.onSearch(mockSession, mockBrowser, "Never Gonna Give", null)
        testDispatcher.scheduler.advanceUntilIdle()

        val searchItems = coordinator.onGetSearchResult(mockSession, mockBrowser, "Never Gonna Give", 0, 20, null)
            .get(2, TimeUnit.SECONDS).value!!
        assertEquals("search_dQw4w9WgXcQ", searchItems[0].mediaId)

        val setFuture = coordinator.onSetMediaItems(mockSession, mockBrowser, mutableListOf(searchItems[0]), 0, 0L)
        assertNotNull(setFuture)
        testDispatcher.scheduler.advanceUntilIdle()

        val itemsWithPos = setFuture!!.get(2, TimeUnit.SECONDS)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", resolvedUrls.firstOrNull())
        assertEquals("https://cdn.example/rick.mp4", itemsWithPos.mediaItems[0].localConfiguration?.uri?.toString())
        assertEquals("Never Gonna Give You Up", coordinator.coordinatorState.value.currentTrack?.title)
    }
}
