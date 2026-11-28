package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class UserSpeechTest {
    @Test fun roomNoiseIsSilence() = assertEquals(0f, userSpeech(.04f), 0f)
    @Test fun ordinarySpeechReachesTheTop() = assertEquals(1f, userSpeech(.6f), 0f)
    @Test fun inBetweenScalesLinearly() = assertEquals(.5f, userSpeech(.3f), .001f)
    @Test fun brokenLevelsAreSilence() = assertEquals(0f, userSpeech(Float.NaN), 0f)
}
