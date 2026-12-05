package com.movifi.mobile

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.movifi.core.database.MobileStreamingPreferencesStore
import com.movifi.core.database.mobile.MobileDatabase
import com.movifi.core.model.MobileStreamingPreferences
import com.movifi.core.model.RemoteCommand
import com.movifi.core.protocol.MovifiProtocolConstants
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [29, 34])
class MobileSmokeTest {

    @Test
    fun `mobile database initializes cleanly with application context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = MobileDatabase.create(context)
        assertNotNull(db.libraryDao())
        assertEquals(1, MovifiProtocolConstants.PROTOCOL_VERSION)
        db.close()
    }

    @Test
    fun `mobile graph wires server pairing hub streaming preferences and health monitor on API 29 and 34`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val graph = MobileAppGraph.get(context)
        assertNotNull(graph.serverController.pairingManager)
        assertNotNull(graph.serverController.wsControlHub)

        val updated = graph.streamingPreferencesStore.update {
            MobileStreamingPreferences(streamReadBufferBytes = 512 * 1024)
        }
        assertEquals(512 * 1024, updated.streamReadBufferBytes)

        val pinState = graph.serverController.generatePairingPin()
        assertEquals(6, pinState.activePin?.length)

        // Dispatching remote command without connected TV fails cleanly without throwing
        val cmdRes = graph.serverController.sendRemoteCommand(RemoteCommand.Play)
        assertTrue(cmdRes.isFailure)
    }
}
