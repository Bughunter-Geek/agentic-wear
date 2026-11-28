package io.github.sirbughunter.agenticwear.update

import java.net.URL
import org.junit.Assert.*
import org.junit.Test

class UpdateDistributionPolicyTest {
    private val publicSource = UpdateSource(URL("https://updates.example/update.json"), UpdateOrigin.PUBLIC)
    private val testerPrivate = UpdateSource(URL("https://relay.example/private-update/manifest"), UpdateOrigin.PRIVATE)
    private val testerPublic = UpdateSource(URL("https://relay.example/private-update/public/manifest"), UpdateOrigin.PRIVATE)

    @Test fun publicDistributionNeverReadsPrivatePreferenceOrConstructsTesterSource() {
        val policy = UpdateDistributionPolicy(false)
        assertFalse(policy.privateTestsEnabled { error("Public binary read private state") })
        assertEquals(listOf(publicSource), policy.sources(listOf(publicSource), false) {
            error("Public binary constructed an authenticated source")
        })
        assertFalse(policy.allows(UpdateOrigin.PRIVATE))
        assertTrue(policy.allows(UpdateOrigin.PUBLIC))
        assertTrue(policy.acceptsArtifact(false, UpdateChannel.PUBLIC, false))
        assertFalse(policy.acceptsArtifact(true, UpdateChannel.PUBLIC, false))
    }

    @Test fun privatePublicPrivateAcrossSuccessiveUpgradesAlwaysRetainsTesterCapability() {
        // The paired preference survives replacement of each in-place tester APK.
        for ((version, target) in listOf(125 to UpdateChannel.PRIVATE, 126 to UpdateChannel.PUBLIC, 127 to UpdateChannel.PRIVATE)) {
            val pairedPrivateSelection = target == UpdateChannel.PRIVATE
            val installedSuccessor = UpdateDistributionPolicy(true)
            val selected = installedSuccessor.privateTestsEnabled { pairedPrivateSelection }
            assertEquals("build $version", target, installedSuccessor.channel(selected))
            assertTrue(installedSuccessor.acceptsArtifact(true, target, selected))
            assertEquals(listOf(if (selected) testerPrivate else testerPublic),
                installedSuccessor.sources(listOf(publicSource), selected) { if (it == UpdateChannel.PRIVATE) testerPrivate else testerPublic })
            assertTrue(installedSuccessor.allowsPrivateUpdates)
            assertFalse(installedSuccessor.allows(UpdateOrigin.PUBLIC))
        }
    }

    @Test fun switchingChannelCannotSelectASwitchlessPublicDistributionArtifact() {
        val tester = UpdateDistributionPolicy(true)
        for (privateSelected in listOf(true, false)) {
            assertFalse(tester.acceptsArtifact(false, UpdateChannel.PUBLIC, privateSelected))
            assertFalse(tester.acceptsArtifact(null, null, privateSelected)) // build 124 / unstamped legacy APK
            assertFalse(tester.acceptsArtifact(true,
                if (privateSelected) UpdateChannel.PUBLIC else UpdateChannel.PRIVATE, privateSelected))
        }
    }

    @Test fun unavailableTesterMirrorFailsClosedWithoutPublicFallback() {
        val tester = UpdateDistributionPolicy(true)
        assertEquals(emptyList<UpdateSource>(), tester.sources(listOf(publicSource), false) { null })
        assertEquals(emptyList<UpdateSource>(), tester.sources(listOf(publicSource), true) { null })
    }

    @Test fun cachedAndRedirectedUrlsCannotCrossTesterTracks() {
        val relay = URL("https://relay.example")
        val pair = "A".repeat(43)
        val privateUrl = URL("https://relay.example/v1/pairs/$pair/private-update/manifest")
        val publicMirror = URL("https://relay.example/v1/pairs/$pair/private-update/public/manifest")
        assertTrue(privateUpdateUrlAllowed(privateUrl, relay, pair, UpdateChannel.PRIVATE))
        assertTrue(privateUpdateUrlAllowed(publicMirror, relay, pair, UpdateChannel.PUBLIC))
        assertFalse(privateUpdateUrlAllowed(privateUrl, relay, pair, UpdateChannel.PUBLIC))
        assertFalse(privateUpdateUrlAllowed(publicMirror, relay, pair, UpdateChannel.PRIVATE))
        assertFalse(publicUpdateUrlAllowed(publicMirror))
    }
}
