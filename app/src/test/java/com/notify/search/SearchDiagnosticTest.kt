package com.notify.search

import com.notify.download.matcher.TrackMatchEngine
import com.notify.download.matcher.YouTubeCandidate
import com.notify.download.spotify.SpotifyTrackMetadata
import com.notify.download.stream.ProviderRoutingPolicy
import com.notify.download.stream.ResolvedStreamProviderChain
import com.notify.ui.search.OnlineSearchViewModel
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Local diagnostic test for Bug 1 (Search & Match filtering).
 * Runs offline with deterministic sample candidates covering:
 * - Devanagari vs Roman spelling
 * - feat./ft. variants
 * - Brackets like (From "Movie")
 * - Remix / Lofi / Slowed / Sad / Female / Unplugged labels
 * - Punjabi spelling variants
 * - B.5 artist channel suffix sanitization on valid titles vs channel names
 * - ProviderRoutingPolicy inclusion for Indian/Punjabi/Indie artists
 * - OnlineSearchViewModel modifier demotion
 */
class SearchDiagnosticTest {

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
    }
}
