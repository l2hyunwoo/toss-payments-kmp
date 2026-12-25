package io.github.l2hyunwoo.tosspayments

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 결과가 오지 않는 회귀는 멈추지 않고 실패하도록 모든 대기에 제한 시간을 둔다. */
class TossPaymentWidgetTest {
    private val config = PaymentWidgetConfig(ClientKey("test_gck_x"), CustomerKey.ANONYMOUS)

    private val commands = mutableListOf<String>()

    private fun widget() = TossPaymentWidget(
        PlatformWebViewController(config), config, PaymentAmount(1000), RenderOptions(), evaluate = { commands += it },
    )

    private fun readyWidget() = widget().also { it.ready() }

    private fun TossPaymentWidget.ready() = handleMessage("""{"event":"ready"}""")

    private fun CoroutineScope.request(widget: TossPaymentWidget, orderId: String): Deferred<PaymentResult> =
        async(start = CoroutineStart.UNDISPATCHED) { widget.requestPayment(PaymentOrder(orderId, "Tee")) }

    private fun TossPaymentWidget.succeed(orderId: String, paymentKey: String = "pk-$orderId") = handleMessage(
        """{"event":"paymentSuccess","payload":{"paymentKey":"$paymentKey","orderId":"$orderId","amount":1000}}""",
    )

    private fun TossPaymentWidget.fail(orderId: String) =
        handleMessage("""{"event":"paymentFail","payload":{"code":"X","message":"m","orderId":"$orderId"}}""")

    private suspend fun Deferred<PaymentResult>.result() = assertNotNull(withTimeoutOrNull(1000) { await() })
    private suspend fun Deferred<PaymentResult>.success() = assertIs<PaymentResult.UnverifiedSuccess>(result())
    private suspend fun Deferred<PaymentResult>.error() = assertIs<PaymentResult.Failure>(result()).error
    private suspend fun TossPaymentWidget.unclaimed() = withTimeoutOrNull(200) { unclaimedSuccesses.first() }

    @Test
    fun success_reachesCallerOnly() = runBlocking {
        val widget = readyWidget()
        val a = request(widget, "A")
        widget.succeed("A")
        assertEquals("A", a.success().orderId)
        assertNull(widget.unclaimed())
    }

    @Test
    fun secondRequest_isRejectedWhileFirstWaits() = runBlocking {
        val widget = readyWidget()
        val a = request(widget, "A")
        assertEquals("NO_ACTIVE_PAYMENT_REQUEST", request(widget, "B").error().code)
        widget.succeed("A")
        assertEquals("A", a.success().orderId)
    }

    @Test
    fun cancelledRequest_freesWidgetAndItsLateSuccessIsUnclaimed() = runBlocking {
        val widget = readyWidget()
        val a = request(widget, "A")
        a.cancel()
        yield()
        val b = request(widget, "B")
        widget.succeed("A")
        assertTrue(b.isActive)
        widget.succeed("B")
        assertEquals("B", b.success().orderId)
        // 결과가 온 뒤에 수집을 시작해도 받는다.
        assertEquals("A", widget.unclaimed()?.orderId)
        assertNull(widget.unclaimed())
    }

    @Test
    fun cancelledRequest_lateFailureDoesNotEndNextRequest() = runBlocking {
        val widget = readyWidget()
        val a = request(widget, "A")
        a.cancel()
        yield()
        val b = request(widget, "B")
        widget.fail("A")
        assertTrue(b.isActive)
        widget.succeed("B")
        assertEquals("B", b.success().orderId)
        assertNull(widget.unclaimed())
    }

    @Test
    fun cancelRightAfterSuccess_movesSuccessToUnclaimed() = runBlocking {
        val widget = readyWidget()
        val a = request(widget, "A")
        widget.succeed("A")
        a.cancel() // 결과는 정해졌지만 호출자가 아직 재개되지 않은 시점
        yield()
        assertTrue(a.isCancelled)
        assertEquals("A", widget.unclaimed()?.orderId)
    }

    @Test
    fun repeatedSuccess_isReportedOnce() = runBlocking {
        val widget = readyWidget()
        val a = request(widget, "A")
        widget.succeed("A")
        a.success()
        val b = request(widget, "B")
        widget.succeed("A")
        assertTrue(b.isActive)
        assertNull(widget.unclaimed())
        widget.succeed("B")
        assertEquals("B", b.success().orderId)
    }

    @Test
    fun widgetFailure_endsWaitingRequest() = runBlocking {
        val widget = readyWidget()
        val a = request(widget, "A")
        widget.handleMessage("""{"event":"failed"}""")
        val error = a.error()
        assertEquals("WIDGET_FAILED", error.code)
        assertEquals("A", error.orderId)
        assertEquals(WidgetStatus.FAILED, widget.status.value)
    }

    @Test
    fun dispose_endsWaitingRequestAndRejectsLaterOnes() = runBlocking {
        val widget = readyWidget()
        val a = request(widget, "A")
        widget.dispose()
        assertEquals("DISPOSED", a.error().code)
        assertEquals("NO_ACTIVE_PAYMENT_REQUEST", request(widget, "B").error().code)
    }

    @Test
    fun pageReload_endsRequestOfOldPageAndResetsSelections() = runBlocking {
        val widget = readyWidget()
        widget.handleMessage("""{"event":"agreement","payload":{"agreedRequiredTerms":true}}""")
        widget.handleMessage("""{"event":"methodChange","payload":{"methodType":"CARD"}}""")
        val a = request(widget, "A")
        widget.renderPage()
        assertEquals("PAGE_RELOADED", a.error().code)
        assertFalse(widget.agreedRequiredTerms.value)
        assertNull(widget.selectedMethod.value)
    }

    @Test
    fun updatedAmount_survivesPageReload() {
        val widget = readyWidget()
        widget.updateAmount(PaymentAmount(500))
        commands.clear()
        widget.renderPage()
        assertTrue(commands.last().contains("renderPaymentMethods({\"value\":500,"), commands.last())
    }

    @Test
    fun amountUpdatedWhileRendering_isAppliedWhenReady() {
        val widget = widget()
        widget.renderPage()
        commands.clear()
        widget.updateAmount(PaymentAmount(500))
        assertTrue(commands.isEmpty())
        widget.ready()
        assertTrue(commands.single().contains("updateAmount({\"value\":500,"), commands.single())
    }

    @Test
    fun collectorCancelledDuringHandOff_doesNotLoseSuccess() = runBlocking {
        val widget = readyWidget()
        val a = request(widget, "A")
        a.cancel()
        yield()
        val collector = async(start = CoroutineStart.UNDISPATCHED) { widget.unclaimedSuccesses.first() }
        widget.succeed("A")
        collector.cancel() // 값은 넘어갔지만 아직 재개되지 않은 시점
        yield()
        assertEquals("A", widget.unclaimed()?.orderId)
    }
}
