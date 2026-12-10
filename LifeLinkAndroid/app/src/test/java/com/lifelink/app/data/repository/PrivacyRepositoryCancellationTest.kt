package com.lifelink.app.data.repository

import java.util.concurrent.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyRepositoryCancellationTest {
    @Test
    fun cancellationIsRethrownInsteadOfConvertedToFailure() = runTest {
        val cancellation =
            try {
                runCatchingCancellable<Unit> {
                    throw CancellationException("conversation was closed")
                }
                null
            } catch (error: CancellationException) {
                error
            }

        assertEquals("conversation was closed", cancellation?.message)
    }

    @Test
    fun ordinaryNetworkFailureIsStillReturnedAsFailure() = runTest {
        val result =
            runCatchingCancellable<Unit> {
                throw IllegalStateException("network unavailable")
            }

        assertTrue(result.isFailure)
        assertEquals("network unavailable", result.exceptionOrNull()?.message)
    }
}
