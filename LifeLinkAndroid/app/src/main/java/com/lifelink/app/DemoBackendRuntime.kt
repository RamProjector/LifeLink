package com.lifelink.app

import android.content.Context
import com.lifelink.app.core.auth.AuthSession
import com.lifelink.app.core.auth.AuthSessionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Keeps the fake backend out of normal debug/release builds. The uiTest build type
 * supplies FakeBackendController in its own source set; reflection avoids linking
 * that test-only server into production APKs.
 */
internal object DemoBackendRuntime {
    private const val CONTROLLER_CLASS = "com.lifelink.app.FakeBackendController"

    fun startIfEnabled(context: Context) {
        if (!BuildConfig.LIFELINK_FAKE_BACKEND) return
        val controller = Class.forName(CONTROLLER_CLASS)
        // MockWebServer performs socket/DNS setup; keep that work off Android's main thread.
        // This is a test-only build and startup waits for the local server before repositories resolve its URL.
        runBlocking(Dispatchers.IO) {
            controller.getMethod("start", Context::class.java).invoke(null, context.applicationContext)
        }

        // The UI-test application ID is separate, so this synthetic session cannot
        // overwrite the real app's saved session. Use the same Keystore-backed
        // persistence path as the production app; never seed raw tokens in prefs.
        runBlocking(Dispatchers.IO) {
            AuthSessionStore(context.applicationContext).save(
                AuthSession(
                    accessToken = "ui-test-only-fake-token",
                    refreshToken = "ui-test-only-fake-refresh-token",
                    userId = "demo-user",
                    email = "demo.requester@lifelink.test",
                    displayName = "Demo Requester",
                    phone = "+639171234567",
                    phoneLinked = true,
                    phoneVerified = true,
                ),
            )
        }
    }

    fun resolveBaseUrl(configuredBaseUrl: String): String {
        if (!BuildConfig.LIFELINK_FAKE_BACKEND) return configuredBaseUrl
        val controller = Class.forName(CONTROLLER_CLASS)
        return controller.getMethod("baseUrl").invoke(null) as? String
            ?: error("The UI-test fake backend did not provide a base URL.")
    }
}
