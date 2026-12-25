package io.github.l2hyunwoo.tosspayments

import platform.Foundation.NSURLErrorCancelled
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorNotConnectedToInternet
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NavigationInterruptionTest {

    @Test
    fun cancelledNavigation_isNotLoadFailure() {
        assertTrue(isInterruption("WebKitErrorDomain", 102))
        assertTrue(isInterruption(NSURLErrorDomain, NSURLErrorCancelled))
    }

    @Test
    fun networkError_isLoadFailure() {
        assertFalse(isInterruption(NSURLErrorDomain, NSURLErrorNotConnectedToInternet))
        assertFalse(isInterruption(NSURLErrorDomain, 102))
    }
}
