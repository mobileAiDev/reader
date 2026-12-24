package com.ldp.reader.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SourceEngineMaintenanceServiceTest {

    @Test
    fun usesMinimalDefaultNotificationCopyWithoutProgressDetails() {
        val serviceSource = File("src/main/java/com/ldp/reader/source/SourceEngineMaintenanceService.kt")
            .readText(Charsets.UTF_8)
        assertEquals("墨舟", MAINTENANCE_NOTIFICATION_TITLE)
        assertEquals("正在后台运行", MAINTENANCE_NOTIFICATION_TEXT)
        assertFalse(serviceSource.contains("后台错章校验"))
        assertFalse(serviceSource.contains(".setProgress("))
    }

    @Test
    fun manifestDeclaresDataSyncForegroundServiceAndPermission() {
        val manifest = File("src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC"))
        assertTrue(manifest.contains("android:name=\".source.SourceEngineMaintenanceService\""))
        assertTrue(manifest.contains("android:exported=\"false\""))
        assertTrue(manifest.contains("android:foregroundServiceType=\"dataSync\""))
    }

    @Test
    fun routerAndProviderWireMaintenanceLifecycleWithoutBumpingSchema45() {
        val router = File("src/main/java/com/ldp/reader/source/BookContentProviderRouter.kt").readText(Charsets.UTF_8)
        val provider = File("src/main/java/com/ldp/reader/source/SourceEngineReaderContentProvider.kt").readText(Charsets.UTF_8)
        val schema = File("src/main/java/com/ldp/reader/source/SourceEngineIntegrityMarkSchema.kt").readText(Charsets.UTF_8)

        assertTrue(router.contains("v8MaintenanceLifecycleListener = SourceEngineMaintenanceService.lifecycleListener"))
        assertTrue(provider.contains("v8MaintenanceLifecycleListener?.onMaintenanceActive()"))
        assertTrue(provider.contains("acquireMaintenanceForegroundHold()"))
        assertTrue(provider.contains("releaseMaintenanceForegroundHold(\"cycle-phase1-finished\")"))
        assertTrue(provider.contains("releaseMaintenanceForegroundHold(\"cycle-phase2-finished\")"))
        assertTrue(provider.contains("v8MaintenanceLifecycleListener?.onMaintenanceIdle(reason)"))
        assertTrue(schema.contains("SOURCE_ENGINE_INTEGRITY_MARK_SCHEMA_VERSION = 48"))
    }
}
