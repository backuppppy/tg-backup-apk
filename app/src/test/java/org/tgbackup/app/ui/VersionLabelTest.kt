package org.tgbackup.app.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class VersionLabelTest {
    @Test
    fun aCiBuildShowsItsRunNumber() {
        assertEquals("גרסה 2.2.37 · בנייה 95", versionLabel("2.2.37", 95))
    }

    @Test
    fun aLocalBuildSaysSo() {
        assertEquals("גרסה 2.2.37 · בנייה מקומית", versionLabel("2.2.37", 0))
    }
}
