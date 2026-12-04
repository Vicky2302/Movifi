package com.movifi.tv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.movifi.core.database.tv.TvDatabase
import com.movifi.core.model.BufferConfig
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class TvSmokeTest {

    @Test
    fun `tv database initializes cleanly and default cache config is 2_5 GiB`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = TvDatabase.create(context)
        assertNotNull(db.cacheDao())
        assertEquals(2_684_354_560L, BufferConfig().maxDiskCacheBytes)
        db.close()
    }
}
