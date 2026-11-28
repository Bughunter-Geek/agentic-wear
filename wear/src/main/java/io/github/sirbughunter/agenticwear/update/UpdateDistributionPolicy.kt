package io.github.sirbughunter.agenticwear.update

internal enum class UpdateChannel { PUBLIC, PRIVATE }

/** Tester capability survives channel changes; general-public binaries never acquire it. */
internal class UpdateDistributionPolicy(val allowsPrivateUpdates: Boolean) {
    fun privateTestsEnabled(readPairedPreference: () -> Boolean): Boolean =
        allowsPrivateUpdates && readPairedPreference()

    fun channel(privateSelected: Boolean): UpdateChannel =
        if (allowsPrivateUpdates && privateSelected) UpdateChannel.PRIVATE else UpdateChannel.PUBLIC

    fun sources(publicSources: List<UpdateSource>, privateSelected: Boolean,
        testerSource: (UpdateChannel) -> UpdateSource?): List<UpdateSource> =
        if (allowsPrivateUpdates) listOfNotNull(testerSource(channel(privateSelected))) else publicSources

    // Both tester tracks use the authenticated paired transport. A missing
    // tester-public mirror must never fall through to a switchless public APK.
    fun allows(origin: UpdateOrigin): Boolean =
        if (allowsPrivateUpdates) origin == UpdateOrigin.PRIVATE else origin == UpdateOrigin.PUBLIC

    fun acceptsArtifact(testerCapable: Boolean?, track: UpdateChannel?, privateSelected: Boolean): Boolean =
        if (allowsPrivateUpdates) testerCapable == true && track == channel(privateSelected)
        else testerCapable == false && track == UpdateChannel.PUBLIC
}
