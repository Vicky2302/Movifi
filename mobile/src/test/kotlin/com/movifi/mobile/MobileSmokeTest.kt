package com.movifi.mobile

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.movifi.core.database.mobile.MobileDatabase
import com.movifi.core.protocol.MovifiProtocolConstants
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MobileSmokeTest {

    @Test
    fun `mobile database initializes cleanly with application context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = MobileDatabase.create(context)
        assertNotNull(db.libraryDao())
        assertEquals(1, MovifiProtocolConstants.PROTOCOL_VERSION)
        db.close()
    }
}
