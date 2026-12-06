package com.notify.playback

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.room.Room
import com.notify.core.model.AudioSource
import com.notify.core.model.PlaybackOrigin
import com.notify.core.model.ProviderId
import com.notify.core.model.QueueEntry
import com.notify.core.model.QueueOrigin
import com.notify.core.model.ResolvedStream
import com.notify.core.model.Track
import com.notify.core.model.TrackId
import com.notify.core.playback.ResolvedPlaybackItemFactory
import com.notify.download.db.DownloadState
import com.notify.download.db.NotiFyDatabase
import com.notify.download.db.ResolutionState
import com.notify.download.db.TrackEntity
import com.notify.download.db.TrackSourceEntity
import com.notify.download.stream.AudioStreamResolver
import com.notify.download.stream.StreamUrlCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class OnlineRepeatFixTest {

    private lateinit var app: Application
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var testScope: TestScope
    private lateinit var db: NotiFyDatabase

    private class StatefulFakePlayer {
        val timeline = mutableListOf<MediaItem>()
        var curIndex = 0
        var curPositionMs = 0L
        var durationMs = 200_000L
        var repeatMode = Player.REPEAT_MODE_OFF
        var playbackState = Player.STATE_READY
        var playCallCount = 0
        var setMediaItemCallCount = 0
        var prepareCallCount = 0
        val seekHistory = mutableListOf<Pair<Int, Long>>()

        val mock: Player = Mockito.mock(Player::class.java).also { p ->
            Mockito.`when`(p.applicationLooper).thenReturn(Looper.getMainLooper())
            Mockito.`when`(p.mediaItemCount).thenAnswer { timeline.size }
            Mockito.`when`(p.currentMediaItemIndex).thenAnswer { curIndex }
            Mockito.`when`(p.currentMediaItem).thenAnswer { timeline.getOrNull(curIndex) }
            Mockito.`when`(p.hasNextMediaItem()).thenAnswer { curIndex + 1 < timeline.size }
            Mockito.`when`(p.hasPreviousMediaItem()).thenAnswer { curIndex > 0 }
            Mockito.`when`(p.currentPosition).thenAnswer { curPositionMs }
            Mockito.`when`(p.duration).thenAnswer { durationMs }
            Mockito.`when`(p.repeatMode).thenAnswer { repeatMode }
            Mockito.`when`(p.playbackState).thenAnswer { playbackState }
            Mockito.`when`(p.getMediaItemAt(anyInt())).thenAnswer { inv ->
                timeline[inv.getArgument<Int>(0)]
            }

            Mockito.doAnswer { inv ->
                repeatMode = inv.getArgument(0)
                null
            }.`when`(p).repeatMode = anyInt()

            Mockito.doAnswer { inv ->
                val item: MediaItem = inv.getArgument(0)
                timeline.add(item)
                null
            }.`when`(p).addMediaItem(Mockito.any(MediaItem::class.java))

            Mockito.doAnswer { inv ->
                val idx: Int = inv.getArgument(0)
                if (idx in timeline.indices) {
                    timeline.removeAt(idx)
                    if (curIndex >= timeline.size && timeline.isNotEmpty()) {
                        curIndex = timeline.size - 1
                    }
                }
                null
            }.`when`(p).removeMediaItem(anyInt())

            Mockito.doAnswer { inv ->
                setMediaItemCallCount++
                val item: MediaItem = inv.getArgument(0)
                val pos: Long = inv.getArgument(1)
                timeline.clear()
                timeline.add(item)
                curIndex = 0
                curPositionMs = pos
                null
            }.`when`(p).setMediaItem(Mockito.any(MediaItem::class.java), anyLong())

            Mockito.doAnswer { inv ->
                setMediaItemCallCount++
                val item: MediaItem = inv.getArgument(0)
                timeline.clear()
                timeline.add(item)
                curIndex = 0
                curPositionMs = 0L
                null
            }.`when`(p).setMediaItem(Mockito.any(MediaItem::class.java))

            Mockito.doAnswer { inv ->
                setMediaItemCallCount++
                @Suppress("UNCHECKED_CAST")
                val items = inv.getArgument<List<MediaItem>>(0)
                val startIdx: Int = inv.getArgument(1)
                val startPos: Long = inv.getArgument(2)
                timeline.clear()
                timeline.addAll(items)
                curIndex = startIdx.coerceIn(0, (timeline.size - 1).coerceAtLeast(0))
                curPositionMs = startPos
                null
            }.`when`(p).setMediaItems(Mockito.anyList(), anyInt(), anyLong())

            Mockito.doAnswer {
                timeline.clear()
                curIndex = 0
                null
            }.`when`(p).clearMediaItems()

            Mockito.doAnswer { inv ->
                val idx: Int = inv.getArgument(0)
                val pos: Long = inv.getArgument(1)
                if (idx in timeline.indices) {
                    curIndex = idx
                    curPositionMs = pos
                }
                seekHistory.add(idx to pos)
                null
            }.`when`(p).seekTo(anyInt(), anyLong())

            Mockito.doAnswer { inv ->
                val pos: Long = inv.getArgument(0)
                curPositionMs = pos
                seekHistory.add(curIndex to pos)
                null
            }.`when`(p).seekTo(anyLong())

            Mockito.doAnswer {
                if (curIndex + 1 < timeline.size) {
                    curIndex++
                    curPositionMs = 0L
                    seekHistory.add(curIndex to 0L)
                }
                null
            }.`when`(p).seekToNextMediaItem()

            Mockito.doAnswer {
                prepareCallCount++
                null
            }.`when`(p).prepare()

            Mockito.doAnswer {
                playCallCount++
                playbackState = Player.STATE_READY
                null
            }.`when`(p).play()
        }
    }

    private class FakeResolver(
        private val handler: (String) -> Result<ResolvedStream> = { Result.failure(IllegalStateException("no stream")) }
    ) : AudioStreamResolver {
        val calls = mutableListOf<String>()
        override suspend fun resolveStream(canonicalYoutubeUrl: String): Result<ResolvedStream> {
            calls.add(canonicalYoutubeUrl)
            return handler(canonicalYoutubeUrl)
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
        StreamUrlCache.clear()
        File(app.filesDir, "playback_snapshot.json").delete()

        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = cm.activeNetwork
        if (active != null) {
            val nc = ShadowNetworkCapabilities.newInstance()
            Shadows.shadowOf(nc).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            Shadows.shadowOf(cm).setNetworkCapabilities(active, nc)
        }
    }

    @After
    fun teardown() {
        StreamUrlCache.clear()
        NotiFyDatabase.setTestInstance(null)
        db.close()
        Dispatchers.resetMain()
    }

    private fun ytTrack(id: String, title: String, durMs: Long = 200_000L): Track = Track(
        id = TrackId.youtube(id),
        title = title,
        artist = "Artist",
        durationMs = durMs,
        source = AudioSource.Remote(ProviderId.YOUTUBE, id)
    )

    private fun spTrack(id: String, title: String, durMs: Long = 200_000L): Track = Track(
        id = TrackId.spotify(id),
        title = title,
        artist = "Artist",
        durationMs = durMs,
        source = AudioSource.Remote(ProviderId.SPOTIFY, id)
    )

    @Test
    fun songEnds_withNextCachedButNotInTimeline_appendsAndPlaysNextIndex() = testScope.runTest {
        val resolver = FakeResolver { url ->
            Result.success(ResolvedStream(streamUrl = url, formatId = "251", bitrate = 128_000, container = "webm", videoId = url.substringAfter("v=")))
        }
        val coordinator = PlaybackQueueCoordinator(app, testDispatcher, testDispatcher, db, resolver)
        coordinator.networkConnectedOverrideForTesting = true
        val fakePlayer = StatefulFakePlayer()
        coordinator.attachPlayerForTesting(fakePlayer.mock, testScope)

        val trackA = ytTrack("vid_a", "Song A")
        val trackB = spTrack("sp_b", "Song B")
        // Track B is stored as a selected YouTube source (Spotify playlist track resolved to YT)
        db.trackDao().insertTrack(
            TrackEntity(
                id = "sp_b",
                title = "Song B",
                artist = "Artist",
                durationMs = 200_000L,
                resolutionState = ResolutionState.MATCHED,
                downloadState = DownloadState.NOT_DOWNLOADED
            )
        )
        db.trackDao().insertSource(
            TrackSourceEntity(
                sourceKey = "sp_b:youtube",
                trackId = "sp_b",
                provider = "YOUTUBE",
                sourceId = "vid_b",
                canonicalUrl = "https://www.youtube.com/watch?v=vid_b",
                confidence = 0.99f,
                durationDeltaMs = 0L,
                artworkUrl = null,
                selected = true
            )
        )

        val entries = listOf(
            QueueEntry("qA", trackA, QueueOrigin.PLAYLIST),
            QueueEntry("qB", trackB, QueueOrigin.PLAYLIST)
        )
        coordinator.playQueue(entries, startIndex = 0, playImmediately = false)
        testDispatcher.scheduler.advanceUntilIdle()

        // Ensure timeline currently only holds Song A (index 0) and cache has only the YT key for Song B
        val itemA = ResolvedPlaybackItemFactory.createMediaItem(trackA, "https://cdn.example/a.mp4", "qA", "youtube:vid_a")
        fakePlayer.timeline.clear()
        fakePlayer.timeline.add(itemA)
        fakePlayer.curIndex = 0
        fakePlayer.playCallCount = 0

        StreamUrlCache.clear()
        // Populate StreamUrlCache ONLY under resolved YouTube key (Bug D repro)
        StreamUrlCache.put(
            "youtube:vid_b",
            ResolvedStream(streamUrl = "https://cdn.example/b.mp4", formatId = "140", bitrate = 128_000, container = "m4a", videoId = "vid_b")
        )

        fakePlayer.playbackState = Player.STATE_ENDED
        coordinator.onPlaybackStateChanged(Player.STATE_ENDED)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("Next item must have been appended to timeline", 2, fakePlayer.timeline.size)
        assertEquals("Player must advance to index 1 (Song B), never seek back to 0", 1, fakePlayer.curIndex)
        assertEquals(1, fakePlayer.playCallCount)
        assertEquals("qB", fakePlayer.timeline[1].mediaId)
    }

    @Test
    fun songEnds_withNothingCachedAndUnresolvable_doesNotRestartCurrentTrack() = testScope.runTest {
        val failingResolver = FakeResolver { Result.failure(IllegalStateException("offline or failed")) }
        val coordinator = PlaybackQueueCoordinator(app, testDispatcher, testDispatcher, db, failingResolver)
        coordinator.networkConnectedOverrideForTesting = true
        val fakePlayer = StatefulFakePlayer()
        coordinator.attachPlayerForTesting(fakePlayer.mock, testScope)

        val trackA = ytTrack("vid_only", "Song Only")
        val entryA = QueueEntry("qOnly", trackA, QueueOrigin.USER, PlaybackOrigin.USER_SEARCH_SELECTION)
        val itemA = ResolvedPlaybackItemFactory.createMediaItem(trackA, "https://cdn.example/only.mp4", "qOnly", "youtube:vid_only")

        coordinator.playResolvedItem(entryA, itemA, playImmediately = false)
        testDispatcher.scheduler.advanceUntilIdle()

        fakePlayer.timeline.clear()
        fakePlayer.timeline.add(itemA)
        fakePlayer.curIndex = 0
        fakePlayer.playCallCount = 0
        fakePlayer.seekHistory.clear()
        fakePlayer.playbackState = Player.STATE_ENDED

        coordinator.onPlaybackStateChanged(Player.STATE_ENDED)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("Timeline must remain 1 item when nothing is cached", 1, fakePlayer.timeline.size)
        assertEquals("Current index must remain 0", 0, fakePlayer.curIndex)
        assertEquals("Must NEVER call play() to restart finished song A", 0, fakePlayer.playCallCount)
    }

    @Test
    fun onPlayerError_onPrebufferedNextItem_doesNotReprepareCurrentAndMovesOn() = testScope.runTest {
        val resolver = FakeResolver { url ->
            Result.success(ResolvedStream(streamUrl = "https://cdn.example/b_fresh.mp4", formatId = "140", bitrate = 128_000, container = "m4a", videoId = url.substringAfter("v=")))
        }
        val coordinator = PlaybackQueueCoordinator(app, testDispatcher, testDispatcher, db, resolver)
        coordinator.networkConnectedOverrideForTesting = true
        val fakePlayer = StatefulFakePlayer()
        coordinator.attachPlayerForTesting(fakePlayer.mock, testScope)

        val trackA = ytTrack("vid_a", "Song A", durMs = 200_000L)
        val trackB = ytTrack("vid_b", "Song B", durMs = 180_000L)
        val entries = listOf(
            QueueEntry("qA", trackA, QueueOrigin.PLAYLIST),
            QueueEntry("qB", trackB, QueueOrigin.PLAYLIST)
        )
        coordinator.playQueue(entries, startIndex = 0, playImmediately = false)
        testDispatcher.scheduler.advanceUntilIdle()

        val itemA = ResolvedPlaybackItemFactory.createMediaItem(trackA, "https://cdn.example/a.mp4", "qA", "youtube:vid_a")
        val itemB = ResolvedPlaybackItemFactory.createMediaItem(trackB, "https://cdn.example/b_bad.mp4", "qB", "youtube:vid_b")
        fakePlayer.timeline.clear()
        fakePlayer.timeline.add(itemA)
        fakePlayer.timeline.add(itemB)
        fakePlayer.curIndex = 0
        fakePlayer.curPositionMs = 175_000L
        fakePlayer.durationMs = 200_000L
        fakePlayer.playbackState = Player.STATE_IDLE
        fakePlayer.setMediaItemCallCount = 0

        val http403OnNext = HttpDataSource.InvalidResponseCodeException(
            403,
            "Forbidden",
            null,
            emptyMap(),
            DataSpec.Builder().setUri(Uri.parse("https://cdn.example/b_bad.mp4")).build(),
            ByteArray(0)
        )
        val playbackException = PlaybackException(
            "Prebuffer next failed",
            http403OnNext,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )

        coordinator.onPlayerError(playbackException)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("Must NOT re-prepare Song A via setMediaItem", 0, fakePlayer.setMediaItemCallCount)
        assertEquals("Player must move forward to freshly resolved Song B (index 1)", 1, fakePlayer.curIndex)
        assertEquals("https://cdn.example/b_fresh.mp4", fakePlayer.timeline[1].localConfiguration?.uri?.toString())
    }

    @Test
    fun onPlayerError_onCurrentItemMidSong_retries403AtPosition_andCapsAtTwoRetries() = testScope.runTest {
        var resolveAttempt = 0
        val resolver = FakeResolver {
            resolveAttempt++
            Result.success(ResolvedStream(streamUrl = "https://cdn.example/a_fresh_$resolveAttempt.mp4", formatId = "140", bitrate = 128_000, container = "m4a", videoId = "vid_curr"))
        }
        val coordinator = PlaybackQueueCoordinator(app, testDispatcher, testDispatcher, db, resolver)
        coordinator.networkConnectedOverrideForTesting = true
        val fakePlayer = StatefulFakePlayer()
        coordinator.attachPlayerForTesting(fakePlayer.mock, testScope)

        val trackA = ytTrack("vid_curr", "Song Mid", durMs = 200_000L)
        val trackB = ytTrack("vid_next", "Song Next", durMs = 200_000L)
        coordinator.playQueue(
            listOf(
                QueueEntry("qCurr", trackA, QueueOrigin.PLAYLIST),
                QueueEntry("qNext", trackB, QueueOrigin.PLAYLIST)
            ),
            startIndex = 0,
            playImmediately = false
        )
        testDispatcher.scheduler.advanceUntilIdle()

        val initialItem = ResolvedPlaybackItemFactory.createMediaItem(
            track = trackA,
            streamUrl = "https://cdn.example/a_320.mp4",
            queueEntryId = "qCurr",
            canonicalMediaKey = "youtube:vid_curr",
            fallbackUrls = listOf("https://cdn.example/a_160.mp4", "https://cdn.example/a_96.mp4", "https://cdn.example/a_64.mp4")
        )
        fakePlayer.timeline.clear()
        fakePlayer.timeline.add(initialItem)
        fakePlayer.curIndex = 0
        fakePlayer.curPositionMs = 45_000L
        fakePlayer.durationMs = 200_000L
        fakePlayer.playbackState = Player.STATE_READY
        fakePlayer.setMediaItemCallCount = 0

        fun buildError(code: Int, uri: String) = PlaybackException(
            "HTTP $code",
            HttpDataSource.InvalidResponseCodeException(
                code, "err", null, emptyMap(),
                DataSpec.Builder().setUri(Uri.parse(uri)).build(), ByteArray(0)
            ),
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )

        // Retry 1: JioSaavn quality fallback resumes at 45_000L
        coordinator.onPlayerError(buildError(404, "https://cdn.example/a_320.mp4"))
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, fakePlayer.setMediaItemCallCount)
        assertEquals(45_000L, fakePlayer.curPositionMs)

        // Retry 2: quality fallback again resumes at 45_000L
        coordinator.onPlayerError(buildError(404, "https://cdn.example/a_160.mp4"))
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, fakePlayer.setMediaItemCallCount)

        // Retry 3: exceeds MAX_ITEM_ERROR_RETRIES (2) -> must NOT call setMediaItem again; must advance to trackB
        coordinator.onPlayerError(buildError(404, "https://cdn.example/a_96.mp4"))
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("Retries on current item must be capped at 2", 2, fakePlayer.setMediaItemCallCount)
        assertEquals("After exceeding max retries, coordinator must advance to Song Next", 1, fakePlayer.curIndex)
        assertEquals("qNext", fakePlayer.timeline[1].mediaId)
    }

    @Test
    fun onPlayerError_403OnCurrentItemMidSong_retriesFromCurrentPosition() = testScope.runTest {
        val resolver = FakeResolver {
            Result.success(ResolvedStream(streamUrl = "https://cdn.example/mid_fresh.mp4", formatId = "140", bitrate = 128_000, container = "m4a", videoId = "vid_mid_403"))
        }
        val coordinator = PlaybackQueueCoordinator(app, testDispatcher, testDispatcher, db, resolver)
        coordinator.networkConnectedOverrideForTesting = true
        val fakePlayer = StatefulFakePlayer()
        coordinator.attachPlayerForTesting(fakePlayer.mock, testScope)

        val track = ytTrack("vid_mid_403", "Song 403", durMs = 200_000L)
        val entry = QueueEntry("q403", track, QueueOrigin.PLAYLIST)
        val item = ResolvedPlaybackItemFactory.createMediaItem(track, "https://cdn.example/mid_403.mp4", "q403", "youtube:vid_mid_403")
        coordinator.playResolvedItem(entry, item, playImmediately = false)
        testDispatcher.scheduler.advanceUntilIdle()

        fakePlayer.timeline.clear()
        fakePlayer.timeline.add(item)
        fakePlayer.curIndex = 0
        fakePlayer.curPositionMs = 52_000L
        fakePlayer.durationMs = 200_000L
        fakePlayer.playbackState = Player.STATE_READY
        fakePlayer.setMediaItemCallCount = 0

        val err403 = PlaybackException(
            "HTTP 403",
            HttpDataSource.InvalidResponseCodeException(
                403, "Forbidden", null, emptyMap(),
                DataSpec.Builder().setUri(Uri.parse("https://cdn.example/mid_403.mp4")).build(), ByteArray(0)
            ),
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )
        coordinator.onPlayerError(err403)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, fakePlayer.setMediaItemCallCount)
        assertEquals(52_000L, fakePlayer.curPositionMs)
        assertEquals("https://cdn.example/mid_fresh.mp4", fakePlayer.timeline[0].localConfiguration?.uri?.toString())
    }

    @Test
    fun songEnds_withRepeatOneEnabled_stillRepeatsCurrentTrack() = testScope.runTest {
        val resolver = FakeResolver()
        val coordinator = PlaybackQueueCoordinator(app, testDispatcher, testDispatcher, db, resolver)
        coordinator.networkConnectedOverrideForTesting = true
        val fakePlayer = StatefulFakePlayer()
        coordinator.attachPlayerForTesting(fakePlayer.mock, testScope)

        val trackA = ytTrack("vid_r1", "Song R1")
        val trackB = ytTrack("vid_r2", "Song R2")
        val itemA = ResolvedPlaybackItemFactory.createMediaItem(trackA, "https://cdn.example/r1.mp4", "qR1", "youtube:vid_r1")
        val itemB = ResolvedPlaybackItemFactory.createMediaItem(trackB, "https://cdn.example/r2.mp4", "qR2", "youtube:vid_r2")

        coordinator.playQueue(
            listOf(
                QueueEntry("qR1", trackA, QueueOrigin.PLAYLIST),
                QueueEntry("qR2", trackB, QueueOrigin.PLAYLIST)
            ),
            startIndex = 0,
            playImmediately = false
        )
        testDispatcher.scheduler.advanceUntilIdle()

        fakePlayer.timeline.clear()
        fakePlayer.timeline.addAll(listOf(itemA, itemB))
        fakePlayer.curIndex = 0
        fakePlayer.curPositionMs = 199_500L
        fakePlayer.repeatMode = Player.REPEAT_MODE_ONE
        fakePlayer.playCallCount = 0
        fakePlayer.playbackState = Player.STATE_ENDED

        coordinator.onPlaybackStateChanged(Player.STATE_ENDED)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("REPEAT_MODE_ONE must stay on index 0", 0, fakePlayer.curIndex)
        assertEquals("REPEAT_MODE_ONE must seek back to 0ms", 0L, fakePlayer.curPositionMs)
        assertTrue("REPEAT_MODE_ONE must call play()", fakePlayer.playCallCount >= 1)
    }
}
