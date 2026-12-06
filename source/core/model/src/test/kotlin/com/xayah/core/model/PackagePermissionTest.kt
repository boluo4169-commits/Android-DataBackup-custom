package com.xayah.core.model

import android.app.AppOpsManager
import com.google.gson.Gson
import com.xayah.core.model.database.PackagePermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PackagePermissionTest {
    private val gson = Gson()

    @Test
    fun `default mode is null and not allowed`() {
        val permission = PackagePermission()
        assertNull(permission.mode)
        assertFalse(permission.isOpsAllowed)
    }

    @Test
    fun `isOpsAllowed reflects allowed versus ignored and null modes`() {
        assertTrue(PackagePermission(mode = AppOpsManager.MODE_ALLOWED).isOpsAllowed)
        assertFalse(PackagePermission(mode = AppOpsManager.MODE_IGNORED).isOpsAllowed)
        assertFalse(PackagePermission(mode = null).isOpsAllowed)
    }

    @Test
    fun `gson deserializes missing mode as null and legacy mode as integer`() {
        val unsetJson = """{"name":"android.permission.FOREGROUND_SERVICE","isGranted":true,"op":76}"""
        val unset = gson.fromJson(unsetJson, PackagePermission::class.java)
        assertNull(unset.mode)
        assertTrue(unset.isGranted)
        assertEquals(76, unset.op)

        val legacyJson = """{"name":"android.permission.SYSTEM_ALERT_WINDOW","isGranted":false,"op":24,"mode":1}"""
        val legacy = gson.fromJson(legacyJson, PackagePermission::class.java)
        assertEquals(AppOpsManager.MODE_IGNORED, legacy.mode)
        assertFalse(legacy.isOpsAllowed)
    }

    @Test
    fun `gson round trip preserves null and explicit modes`() {
        val unset = PackagePermission(name = "android.permission.WAKE_LOCK", isGranted = true, op = 40, mode = null)
        val decodedUnset = gson.fromJson(gson.toJson(unset), PackagePermission::class.java)
        assertEquals(unset, decodedUnset)
        assertNull(decodedUnset.mode)

        val allowed = PackagePermission(
            name = "android.permission.REQUEST_INSTALL_PACKAGES",
            isGranted = false,
            op = 66,
            mode = AppOpsManager.MODE_ALLOWED,
        )
        val decodedAllowed = gson.fromJson(gson.toJson(allowed), PackagePermission::class.java)
        assertEquals(allowed, decodedAllowed)
        assertTrue(decodedAllowed.isOpsAllowed)
    }
}
