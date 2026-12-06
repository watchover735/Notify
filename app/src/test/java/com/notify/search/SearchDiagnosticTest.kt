package com.notify.search

import android.app.Application
import androidx.room.Room
import com.notify.auth.AuthRepository
import com.notify.download.db.NotiFyDatabase
import com.notify.download.matcher.InnerTubeYouTubeMusicSearchProvider
import com.notify.download.matcher.OnlineCatalogSearchProvider
import com.notify.download.matcher.TrackMatchEngine
import com.notify.download.matcher.YouTubeCandidate
import com.notify.download.spotify.SpotifyTrackMetadata
import com.notify.download.stream.JioSaavnStreamResolver
import com.notify.download.stream.ProviderRoutingPolicy
import com.notify.download.stream.ResolvedStreamProviderChain
import com.notify.download.stream.SoundCloudStreamResolver
import com.notify.ui.search.OnlineSearchUiState
import com.notify.ui.search.OnlineSearchViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SearchDiagnosticTest {

    private lateinit var app: Application
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var testScope: TestScope
    private lateinit var db: NotiFyDatabase
    private lateinit var savedDefaultLocale: Locale

    @Before
    fun setup() {
        savedDefaultLocale = Locale.getDefault()
        Dispatchers.setMain(testDispatcher)
        app = RuntimeEnvironment.getApplication()
        testScope = TestScope(testDispatcher)
        db = Room.inMemoryDatabaseBuilder(app, NotiFyDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
    }

    @After
    fun teardown() {
        Locale.setDefault(savedDefaultLocale)
        db.close()
        Dispatchers.resetMain()
    }

    private data class QueryProbe(
        val label: String,
        val query: String,
        val expectedTitle: String,
        val expectedArtist: String,
        val expectedDurationMs: Long,
        val candidates: List<YouTubeCandidate>
    )

    @Test
    fun diagnoseSearchFiltersAndSanitization() {
        val probes = listOf(
            QueryProbe(
                label = "Devanagari vs Romanized",
                query = "जीने लगा हूँ Atif Aslam",
                expectedTitle = "जीने लगा हूँ",
                expectedArtist = "Atif Aslam",
                expectedDurationMs = 236_000L,
                candidates = listOf(
                    YouTubeCandidate("v1", "Jeene Laga Hoon", "Atif Aslam", 237_000L),
                    YouTubeCandidate("v2", "Jeene Laga Hoon (Slowed & Reverb)", "Lofi Vibes", 270_000L)
                )
            ),
            QueryProbe(
                label = "Movie Bracket Tag (From \"Movie\")",
                query = "Satranga Arijit Singh",
                expectedTitle = "Satranga",
                expectedArtist = "Arijit Singh",
                expectedDurationMs = 271_000L,
                candidates = listOf(
                    YouTubeCandidate("v3", "Satranga (From \"ANIMAL\")", "Arijit Singh", 271_000L),
                    YouTubeCandidate("v4", "Satranga Remix", "DJ Chetas", 250_000L)
                )
            ),
            QueryProbe(
                label = "False Modifier Words in Legit Titles",
                query = "Slowly Luis Fonsi",
                expectedTitle = "Slowly",
                expectedArtist = "Luis Fonsi",
                expectedDurationMs = 210_000L,
                candidates = listOf(
                    YouTubeCandidate("v5", "Slowly", "Luis Fonsi", 210_000L),
                    YouTubeCandidate("v6", "Slowly (Acoustic)", "Someone", 205_000L)
                )
            ),
            QueryProbe(
                label = "Unplugged / Sad / Female Official Variants",
                query = "Channa Mereya Arijit Singh",
                expectedTitle = "Channa Mereya",
                expectedArtist = "Arijit Singh",
                expectedDurationMs = 289_000L,
                candidates = listOf(
                    YouTubeCandidate("v7", "Channa Mereya (Sad Version)", "Arijit Singh", 240_000L),
                    YouTubeCandidate("v8", "Channa Mereya (Unplugged)", "Arijit Singh", 250_000L)
                )
            ),
            QueryProbe(
                label = "Punjabi Spelling Variant",
                query = "295 Sidhu Moose Wala",
                expectedTitle = "295",
                expectedArtist = "Sidhu Moose Wala",
                expectedDurationMs = 272_000L,
                candidates = listOf(
                    YouTubeCandidate("v9", "295 (Official Audio)", "Sidhu Moosewala", 272_000L)
                )
            )
        )

        println("=== SEARCH DIAGNOSTIC PROBE REPORT ===")
        for (probe in probes) {
            val meta = SpotifyTrackMetadata(
                id = "probe_${probe.label}",
                title = probe.expectedTitle,
                artists = listOf(probe.expectedArtist),
                album = null,
                releaseYear = null,
                durationMs = probe.expectedDurationMs,
                artworkUrl = null
            )

            val (jioRouted, jioReason) = ProviderRoutingPolicy.evaluateJioSaavnRouting(
                query = probe.query,
                title = probe.expectedTitle,
                artist = probe.expectedArtist
            )

            var acceptedChain = 0
            println("\n[PROBE] ${probe.label} | query=\"${probe.query}\" | jioSaavnRouted=$jioRouted ($jioReason)")
            println("  Raw candidates: ${probe.candidates.size}")
            for (cand in probe.candidates) {
                val tmScore = TrackMatchEngine.scoreCandidate(meta, cand)
                val compat = ResolvedStreamProviderChain.isCandidateCompatible(
                    provider = "probe",
                    candidateTitle = cand.title,
                    expectedTitle = probe.expectedTitle,
                    expectedArtist = probe.expectedArtist
                )
                val mods = ResolvedStreamProviderChain.extractModifiers(cand.title)
                if (compat) acceptedChain++
                println(
                    "    - \"${cand.title}\" (${cand.channelTitle}) -> " +
                        "TrackMatchEngineScore=${"%.3f".format(tmScore)}, " +
                        "ModifierGatePass=$compat, detectedMods=$mods"
                )
            }
            println("  Filtered count (ModifierGate): $acceptedChain / ${probe.candidates.size}")
        }

        // B.5 sanitizeArtist probes on query strings and channel names
        val sanitizeProbes = listOf(
            "Atif Aslam - Topic",
            "Make It Official",
            "Hot Topic",
            "Kesariya Arijit Singh Official"
        )
        println("\n[B.5 SANITIZER PROBES]")
        for (input in sanitizeProbes) {
            println("  \"$input\" -> \"${ResolvedStreamProviderChain.sanitizeArtist(input)}\"")
        }

        // ProviderRoutingPolicy gap probes (Indie/newer South Asian artists)
        val routingProbes = listOf(
            "Talwiinder Wishes",
            "Aditya Rikhari Sahiba",
            "Hasan Raheem Wishes",
            "Arijit Singh Kesariya"
        )
        println("\n[PROVIDER ROUTING PROBES]")
        for (q in routingProbes) {
            val (routed, reason) = ProviderRoutingPolicy.evaluateJioSaavnRouting(q)
            println("  \"$q\" -> jioSaavn=$routed ($reason)")
        }

        assertTrue(OnlineSearchViewModel.MODIFIER_WORDS.isNotEmpty())
        assertTrue(ProviderRoutingPolicy.evaluateJioSaavnRouting("Talwiinder Wishes").first)
        assertTrue(ProviderRoutingPolicy.evaluateJioSaavnRouting("Aditya Rikhari Sahiba").first)
        assertTrue(ProviderRoutingPolicy.evaluateJioSaavnRouting("Hasan Raheem Wishes").first)
    }

    @Test
    fun fix3_searchLimitIs15_andEmptyResultsAreNotCachedInSessionOrRoom() = testScope.runTest {
        assertEquals(15, OnlineSearchViewModel.SEARCH_LIMIT)
        val requestedLimits = mutableListOf<Int>()
        val queriesSeen = mutableListOf<String>()
        var nextResults: List<YouTubeCandidate> = emptyList()

        val fakePrimary = object : OnlineCatalogSearchProvider {
            override suspend fun search(query: String, limit: Int): Result<List<YouTubeCandidate>> {
                queriesSeen.add(query)
                requestedLimits.add(limit)
                return Result.success(nextResults)
            }
        }
        val fakeFallback = object : OnlineCatalogSearchProvider {
            override suspend fun search(query: String, limit: Int): Result<List<YouTubeCandidate>> {
                return Result.success(nextResults)
            }
        }

        val vm = OnlineSearchViewModel(
            application = app,
            innerTubeProvider = fakePrimary,
            fallbackProvider = fakeFallback,
            searchHistoryDao = db.searchHistoryDao()
        )

        // 1. Empty result search must request limit=15 and NOT cache empty list in session or Room
        nextResults = emptyList()
        vm.searchOnline("nonexistent_track_probe")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value is OnlineSearchUiState.Empty)
        assertEquals(15, requestedLimits.first())
        assertTrue(
            "Empty search results must NOT be persisted to Room candidate cache",
            db.searchHistoryDao().getCachedCandidates("nonexistent_track_probe").isEmpty()
        )

        // 2. Re-running the same empty query must hit the provider again (not served from sessionCache)
        vm.searchOnline("nonexistent_track_probe")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("Provider must be called again for previously empty query", 2, queriesSeen.size)

        // 3. Non-empty search IS cached cleanly
        nextResults = (1..15).map { i ->
            YouTubeCandidate("vid_$i", "Song Title $i", "Artist $i", 180_000L)
        }
        vm.searchOnline("valid_15_results")
        testDispatcher.scheduler.advanceUntilIdle()
        val state = vm.uiState.value as OnlineSearchUiState.Results
        assertEquals(15, state.candidates.size)

        val callsBeforeRepeat = queriesSeen.size
        vm.searchOnline("valid_15_results")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("Non-empty results must hit sessionCache", callsBeforeRepeat, queriesSeen.size)
        assertEquals(15, db.searchHistoryDao().getCachedCandidates("valid_15_results").size)
    }

    @Test
    fun fix3_innerTubeLocale_usesDeviceLocaleOrDefaultsToIN_andFallsBackToUs() = testScope.runTest {
        assertEquals("en" to "IN", InnerTubeYouTubeMusicSearchProvider.resolveClientLocale(Locale("", "")))
        assertEquals("hi" to "IN", InnerTubeYouTubeMusicSearchProvider.resolveClientLocale(Locale("hi", "IN")))
        assertEquals("en" to "US", InnerTubeYouTubeMusicSearchProvider.resolveClientLocale(Locale("en", "US")))

        Locale.setDefault(Locale("en", "IN"))
        val seenLocales = mutableListOf<Pair<String, String>>()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val bodyBuffer = Buffer()
                req.body?.writeTo(bodyBuffer)
                val json = JSONObject(bodyBuffer.readUtf8())
                val clientObj = json.getJSONObject("context").getJSONObject("client")
                val hl = clientObj.getString("hl")
                val gl = clientObj.getString("gl")
                seenLocales.add(hl to gl)

                val bodyJson = if (gl == "US") {
                    buildInnerTubeJson(listOf("fallback_us_1" to "US Fallback Track"))
                } else {
                    buildInnerTubeJson(emptyList())
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyJson.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val provider = InnerTubeYouTubeMusicSearchProvider(mockClient)
        val res = provider.search("Sahiba Aditya Rikhari", limit = 15)
        assertTrue(res.isSuccess)
        assertEquals(1, res.getOrThrow().size)
        assertEquals("fallback_us_1", res.getOrThrow()[0].videoId)
        assertTrue("First call must use IN locale", seenLocales.any { it.second == "IN" })
        assertTrue("Fallback must retry with US locale when IN is empty", seenLocales.any { it == ("en" to "US") })
    }

    @Test
    fun fix3_attempt2BroadRetry_triggersOnUnder8OrMissingTokens_andDedupesKeepingPrimaryFirst() = testScope.runTest {
        Locale.setDefault(Locale("en", "IN"))
        val fewAttempt1 = listOf(YouTubeCandidate("v1", "Sahiba", "Aditya", 180_000L))
        assertTrue(InnerTubeYouTubeMusicSearchProvider.shouldRunBroadRetry("Sahiba", fewAttempt1))

        val irrelevantAttempt1 = (1..10).map { i ->
            YouTubeCandidate("irr_$i", "Completely Unrelated $i", "Channel", 180_000L)
        }
        assertTrue(InnerTubeYouTubeMusicSearchProvider.shouldRunBroadRetry("Sahiba", irrelevantAttempt1))

        val goodAttempt1 = (1..10).map { i ->
            YouTubeCandidate("ok_$i", "Sahiba Track $i", "Aditya Rikhari", 180_000L)
        }
        assertFalse(InnerTubeYouTubeMusicSearchProvider.shouldRunBroadRetry("Sahiba", goodAttempt1))

        val filterCalls = mutableListOf<String?>()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                val json = JSONObject(buf.readUtf8())
                val params = if (json.has("params")) json.getString("params") else null
                filterCalls.add(params)

                val bodyJson = if (params != null) {
                    buildInnerTubeJson(listOf("vid_a" to "Song A Filtered", "vid_b" to "Song B Filtered"))
                } else {
                    // Broad retry returns an overlapping videoId + two new items
                    buildInnerTubeJson(listOf("vid_b" to "Song B Duplicate", "vid_c" to "Song C Broad", "vid_d" to "Song D Broad"))
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyJson.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val provider = InnerTubeYouTubeMusicSearchProvider(mockClient)
        val merged = provider.search("Song", limit = 15).getOrThrow()
        assertEquals(listOf("vid_a", "vid_b", "vid_c", "vid_d"), merged.map { it.videoId })
        assertEquals("Song B Filtered", merged[1].title) // Primary SONGS_FILTER item kept over duplicate
        assertEquals(2, filterCalls.size)
    }

    @Test
    fun fix3_jioSaavnAndSoundCloud_doNotSanitizeFullQueryTitles() = testScope.runTest {
        val capturedPayloads = mutableListOf<JSONObject>()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedPayloads.add(JSONObject(buf.readUtf8()))
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"success":true,"streamUrl":"https://cdn.example/s.mp4"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()
        val authRepo = object : AuthRepository {
            override fun getCurrentAccessToken(): String = "tok"
        }

        val jio = JioSaavnStreamResolver(mockClient, timeoutMs = 2000L, authRepository = authRepo)
        val sc = SoundCloudStreamResolver(mockClient, timeoutMs = 2000L, authRepository = authRepo)

        jio.resolveStream(query = "Make It Official", expectedTitle = "Make It Official", expectedArtist = "Artist - Topic")
        sc.resolveStream(query = "Hot Topic", expectedTitle = "Hot Topic", expectedArtist = "Singer VEVO")

        assertEquals("Make It Official", capturedPayloads[0].getString("query"))
        assertEquals("Artist", capturedPayloads[0].getString("expectedArtist"))
        assertEquals("Hot Topic", capturedPayloads[1].getString("query"))
        assertEquals("Singer", capturedPayloads[1].getString("expectedArtist"))
    }

    private fun buildInnerTubeJson(items: List<Pair<String, String>>): String {
        val contentsArr = JSONArray()
        for ((vid, title) in items) {
            val run = JSONObject().apply {
                put("text", title)
                put("navigationEndpoint", JSONObject().apply {
                    put("watchEndpoint", JSONObject().put("videoId", vid))
                })
            }
            val col0 = JSONObject().put("musicResponsiveListItemFlexColumnRenderer",
                JSONObject().put("text", JSONObject().put("runs", JSONArray().put(run))))
            val col1 = JSONObject().put("musicResponsiveListItemFlexColumnRenderer",
                JSONObject().put("text", JSONObject().put("runs", JSONArray()
                    .put(JSONObject().put("text", "Test Artist"))
                    .put(JSONObject().put("text", " • "))
                    .put(JSONObject().put("text", "3:10")))))
            contentsArr.put(JSONObject().put("musicResponsiveListItemRenderer",
                JSONObject().put("flexColumns", JSONArray().put(col0).put(col1))))
        }
        return JSONObject().put("contents",
            JSONObject().put("tabbedSearchResultsRenderer",
                JSONObject().put("tabs", JSONArray().put(
                    JSONObject().put("tabRenderer",
                        JSONObject().put("content",
                            JSONObject().put("sectionListRenderer",
                                JSONObject().put("contents", JSONArray().put(
                                    JSONObject().put("musicShelfRenderer",
                                        JSONObject().put("contents", contentsArr)))))))))))
            .toString()
    }
}
