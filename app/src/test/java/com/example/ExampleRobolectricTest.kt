package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.camera.SessionFileLogger
import com.example.camera.model.LogLevel
import com.example.camera.model.SessionLogEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read string from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Optica", appName)
    }

    @Test
    fun `session file logger persists log entry without crashing`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val logger = SessionFileLogger(context)
        val path = logger.appendEntries(
            listOf(SessionLogEntry("12:00:00.000", "0", LogLevel.INFO, "Test log")),
        )
        assertTrue(path.isNotBlank())
    }
}
