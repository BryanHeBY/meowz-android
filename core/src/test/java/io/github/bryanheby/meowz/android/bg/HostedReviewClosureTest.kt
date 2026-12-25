package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.bg.HostedModeCoordinator.Channel
import io.github.bryanheby.meowz.android.bg.HostedModeCoordinator.Failure
import io.github.bryanheby.meowz.android.bg.HostedModeCoordinator.Mode
import org.junit.Assert.*
import org.junit.Test

class HostedReviewClosureTest {
    private val network = 7UL
    private val reviewId = "ad5a88dc-21e2-4440-919a-42aa37a465b7"

    @Test fun startupFailureKeepsItsCancelableReceiptAfterIntentRollback() {
        checkFailure("rt_start_failed", recovery = false)
    }

    @Test fun nativeInstallRejectionHasItsOwnRecoveryReceipt() {
        checkFailure("native_installation_rejected", recovery = true)
    }

    @Test fun missingAndroidInstallationKeepsItsCancelableReceipt() {
        checkFailure("android_installation_missing", recovery = true)
    }

    @Test fun routeInstallFailureKeepsItsCancelableReceipt() {
        checkFailure("route_install_failed", recovery = true)
    }

    private fun checkFailure(reason: String, recovery: Boolean) {
        val model = HostedModeCoordinator()
        val proxy = model.requestProxy(true)
        assertTrue(model.installed(proxy, proxy.desired))
        val firstPlan = model.installationSequence
        val request = model.openReview(reviewId, network)
        if (recovery) assertTrue(model.installed(request, proxy.desired, recovery = true))
        model.failReview(request, reason)
        model.reject(request, Failure(Channel.RustTier, reason))
        assertNull(model.request.desired.rustTier)
        assertEquals(Mode(proxy = true), model.actual)
        assertEquals(reason, model.review?.failure)
        assertEquals(recovery, model.installationCameFromRecovery)
        if (recovery) assertNotEquals(firstPlan, model.installationSequence)
        else assertEquals(firstPlan, model.installationSequence)
        assertTrue(model.ownsReview(reviewId, network))
        assertTrue(model.closeReview(reviewId, network))
        assertFalse(model.closeReview(reviewId, network))
        assertEquals(Mode(proxy = true), model.actual)
    }

    @Test fun lateFailureAndCancelDoNotMutateTheRetriedReview() {
        val model = HostedModeCoordinator()
        val canceled = model.openReview(reviewId, network)
        val nextId = "5bc27ab6-9fdd-4946-ae66-c3b2bae0431c"
        val retry = model.openReview(nextId, network)
        model.failReview(canceled, "route_install_failed")
        assertNull(model.review?.failure)
        assertFalse(model.closeReview(reviewId, network))
        assertTrue(model.ownsReview(nextId, network))
        assertTrue(model.current(retry))
    }

    @Test fun equalRequestFromAnotherServiceCannotPublish() {
        val oldRequest = HostedModeCoordinator().requestProxy(true)
        val replacement = HostedModeCoordinator()
        val newRequest = replacement.requestProxy(true)
        assertEquals(oldRequest.generation, newRequest.generation)
        assertFalse(replacement.installed(oldRequest, oldRequest.desired))
        assertTrue(replacement.installed(newRequest, newRequest.desired))
    }
}
