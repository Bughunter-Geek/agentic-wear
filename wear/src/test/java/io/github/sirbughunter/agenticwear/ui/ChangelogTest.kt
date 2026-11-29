package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangelogTest {
    @Test fun changelogCoversAllMoodsWithoutPrivateOrPersonalDetails() {
        val history = watchChangelogSections(isPaired = true)
        assertTrue(history.all { section -> section.title.isNotBlank() && section.releases.isNotEmpty() })
        val releases = history.flatMap { it.releases }
        assertEquals(releases.size, releases.map { it.label }.toSet().size)
        assertTrue(releases.all { release ->
            release.label.isNotBlank() && release.items.isNotEmpty() &&
                release.items.all { it.title.isNotBlank() && it.detail.isNotBlank() } &&
                release.items.size == release.items.map { it.title }.toSet().size
        })
        val kinds = releases.flatMap { it.items }.map { it.kind }.toSet()
        assertEquals(setOf(ChangelogKind.BIG, ChangelogKind.COOL, ChangelogKind.POLISH), kinds)
        assertEquals(setOf("🎉", "🔥", "✨"), kinds.map { it.emoji }.toSet())

        val combined = releases.joinToString("\n") { release ->
            release.label + "\n" + release.items.joinToString("\n") { "${it.title} ${it.detail}" }
        }.lowercase()
        for (forbidden in listOf("hendrik", "lumen", "workers.dev", "bughunter", "private-update", "audiotrack")) {
            assertTrue("Changelog contained forbidden term: $forbidden", forbidden !in combined)
        }
    }

    @Test fun testerNotesRequireTheOwnerArtifactAndAPairing() {
        val unpaired = watchChangelogSections(isPaired = false)
        val paired = watchChangelogSections(isPaired = true)
        val testerSections = paired.dropLast(2)

        assertEquals(listOf("Public Beta releases", "Public Alpha releases"), unpaired.map { it.title })
        assertEquals(unpaired, paired.takeLast(2))
        assertEquals(listOf(423, 404, 399, 394), unpaired.first().releases.map { it.buildCode })
        assertTrue(unpaired.last().releases.all { it.buildCode == null })
        assertEquals(BuildConfig.OWNER_CHANGELOG_INCLUDED, testerSections.isNotEmpty())
        if (BuildConfig.PUBLIC_TRACK) assertEquals(unpaired, paired)
    }

    @Test fun ownerNotesKeepDistinctBuildsUnderTheSameVersionName() {
        if (!BuildConfig.OWNER_CHANGELOG_INCLUDED) return
        val sections = watchChangelogSections(isPaired = true)
        val testerReleases = sections.single { it.title == "Alpha 1 tester builds" }.releases
        val alphaHistory = testerReleases.filter { it.versionName == "2.0.0-alpha.1" }
        val backfilledBuilds = alphaHistory.filter { it.buildCode?.let { build -> build in 335..351 } == true }
        assertEquals((351 downTo 335).toList(), backfilledBuilds.map { it.buildCode })
        assertEquals(listOf(348), alphaHistory.filter { it.matchesInstalled("2.0.0-alpha.1", 348) }.map { it.buildCode })
        assertTrue(backfilledBuilds.none { it.matchesInstalled("2.0.0-alpha.1", 352) })

        val build351 = backfilledBuilds.first()
        assertEquals(
            listOf("Instant Read-Aloud volume", "What’s new in Settings", "Longer chat reading window"),
            build351.headlineItems.map { it.title },
        )
        assertTrue(build351.items.any { it.title == "Startup with automatic reading" })
        assertEquals("2.0-private · Build 352",
            sections.flatMap { it.releases }.single { it.matchesInstalled("2.0-private", 352) }.label)
        assertEquals(
            listOf("Private builds 278–334", "Private builds 218–277", "Private builds 170–214", "Private builds 126–169"),
            sections.map { it.title }.filter { it.startsWith("Private builds ") },
        )
    }

    @Test fun publicChangelogShowsPublicReleasesOnly() {
        val publicHistory = watchChangelogSections(isPaired = false).last().releases
        val versions = publicHistory.map { it.versionName }
        assertEquals("0.6.39-alpha", versions.first())
        assertEquals("0.1.6", versions.last())
        assertTrue(publicHistory.all { it.buildCode == null })
        assertTrue(publicHistory.single { it.versionName == "0.6.38-alpha" }.matchesInstalled("0.6.38-alpha", 120))
    }

    @Test fun headlinesIncludeAllFeaturesAndFixOnlyReleasesKeepTheirHighlights() {
        val releases = watchChangelogSections(isPaired = false).last().releases
        val liveChats = releases.single { it.versionName == "0.4.0-alpha" }
        assertEquals(listOf("Live chats on the Watch", "Voice revisions", "Voice replies", "Steer supported turns"),
            liveChats.headlineItems.map { it.title })
        val fixesOnly = releases.single { it.versionName == "0.6.25-alpha" }
        assertEquals(fixesOnly.items, fixesOnly.headlineItems)
    }

    @Test fun changelogScreenBelongsToSettingsAndUnwindsToCaller() {
        assertTrue(WearScreen.SETTINGS_CHANGELOG in SettingsPages)
        val fromRoot = ScreenNavigation(listOf(WearScreen.HOME, WearScreen.SETTINGS))
            .moveTo(WearScreen.SETTINGS_CHANGELOG)
        assertEquals(WearScreen.SETTINGS, fromRoot.parent)
        val fromUpdates = ScreenNavigation(listOf(WearScreen.HOME, WearScreen.SETTINGS))
            .moveTo(WearScreen.SETTINGS_UPDATES)
            .moveTo(WearScreen.SETTINGS_CHANGELOG)
        assertEquals(WearScreen.SETTINGS_UPDATES, fromUpdates.parent)
        assertTrue(WearScreen.SETTINGS_CHANGELOG_RELEASE in SettingsPages)
        val detail = fromUpdates.moveTo(WearScreen.SETTINGS_CHANGELOG_RELEASE)
        assertEquals(WearScreen.SETTINGS_CHANGELOG, detail.parent)
        val back = detail.moveTo(detail.parent, swiped = true)
        assertEquals(fromUpdates.path, back.path)
        assertTrue(back.backwards && back.fromSwipe)
    }
}
