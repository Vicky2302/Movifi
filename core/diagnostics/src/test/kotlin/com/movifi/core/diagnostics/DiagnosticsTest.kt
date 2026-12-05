package com.movifi.core.diagnostics

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.movifi.core.model.DiskCacheAllocation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [29, 34])
class DiagnosticsTest {

    @Test
    fun `cache location manager discovers internal cache cleanly on API 29 and API 34`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = AndroidCacheLocationManager(context)
        val locations = manager.listAvailableLocations()
        assertTrue(locations.isNotEmpty())
        val internal = locations.firstOrNull { it.locationId == DiskCacheAllocation.DEFAULT_CACHE_LOCATION_ID }
        assertNotNull(internal)
        assertTrue(internal.isWritable)

        val resolved = manager.resolveDirectory("non_existent_id")
        assertTrue(resolved.exists())
        assertEquals("movifi_buffer", resolved.name)
    }

    @Test
    fun `memory and health monitors report valid metrics on Android 10 and 14`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val memory = AndroidMemoryMonitor(context).queryMemory()
        assertTrue(memory.maxJvmHeapBytes > 0L)
        assertTrue(memory.availableSystemBytes > 0L)

        val health = AndroidDeviceHealthMonitor(context).captureHealthSnapshot(throughputBps = 50_000_000L)
        assertEquals(50_000_000L, health.throughputBps)
        assertNotNull(health.thermalLevel)
    }
}
