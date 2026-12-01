package com.tivimatelite.web

import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAdminServerManagerTest {

    @Test
    fun startPath_logsStartupDiagnostics() {
        val source = java.io.File(
            "src/main/java/com/tivimatelite/web/LocalAdminServerManager.kt"
        ).readText()

        assertTrue(
            "start() should log startup diagnostics to FileLogStore",
            source.contains("FileLogStore.i(TAG, \"Starting local admin server") ||
                source.contains("FileLogStore.w(TAG, \"Local admin server start failed")
        )
    }
}
