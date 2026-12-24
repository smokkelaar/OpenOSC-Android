package org.openosc.android

import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.openosc.android.ui.AdaptivePanes
import org.openosc.android.ui.Screen
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-hdpi")
class AdaptivePanesTest {
    @get:Rule
    val compose = createComposeRule()

    /** Turning a tablet or opening a foldable changes the columns; typed text has to survive it. */
    @Test
    fun typedTextSurvivesAChangeOfColumns() {
        var columns by mutableStateOf(1)
        compose.setContent {
            AdaptivePanes(
                listOf(
                    { Text("first") },
                    {
                        var text by remember { mutableStateOf("") }
                        TextField(text, { text = it })
                    },
                    { Text("last") },
                ),
                columns,
            )
        }
        compose.onNode(hasSetTextAction()).performTextInput("4k7")
        for (n in listOf(3, 2, 1)) {
            columns = n
            compose.waitForIdle()
            for (t in listOf("first", "4k7", "last")) compose.onNodeWithText(t).assertExists()
        }
    }

    @Test
    fun layoutForEachWindow() {
        fun of(w: Int, h: Int) = Screen(w.dp, h.dp).let { Triple(it.rail, it.short, it.columns) }
        assertEquals("phone", Triple(false, false, 1), of(400, 860))
        assertEquals("phone on its side", Triple(true, true, 2), of(860, 400))
        assertEquals("foldable, open", Triple(false, false, 1), of(673, 841))
        assertEquals("tablet, upright", Triple(false, false, 2), of(800, 1280))
        assertEquals("tablet", Triple(true, false, 3), of(1280, 800))
        assertEquals("half of a tablet in split screen", Triple(false, false, 1), of(630, 800))
    }
}
