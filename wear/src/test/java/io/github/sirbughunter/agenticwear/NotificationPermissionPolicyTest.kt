package io.github.sirbughunter.agenticwear

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPermissionPolicyTest {
    @Test fun requestsOnlyAfterPairingOnAndroid13PlusWhenNotGrantedOrRequested() {
        assertFalse(shouldRequestNotificationPermission(33, isPaired = false, isDemo = false, alreadyGranted = false, alreadyRequested = false))
        assertFalse(shouldRequestNotificationPermission(33, isPaired = true, isDemo = true, alreadyGranted = false, alreadyRequested = false))
        assertFalse(shouldRequestNotificationPermission(32, isPaired = true, isDemo = false, alreadyGranted = false, alreadyRequested = false))
        assertFalse(shouldRequestNotificationPermission(33, isPaired = true, isDemo = false, alreadyGranted = true, alreadyRequested = false))
        assertFalse(shouldRequestNotificationPermission(33, isPaired = true, isDemo = false, alreadyGranted = false, alreadyRequested = true))
        assertTrue(shouldRequestNotificationPermission(33, isPaired = true, isDemo = false, alreadyGranted = false, alreadyRequested = false))
    }
}
