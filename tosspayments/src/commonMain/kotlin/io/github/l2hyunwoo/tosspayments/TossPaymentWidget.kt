package io.github.l2hyunwoo.tosspayments

import androidx.compose.runtime.Stable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext

/**
 * 결제 위젯 인스턴스에 대한 명령형 핸들. [rememberTossPaymentWidget]로 얻고
 * [TossPaymentWidgetSurface]가 mount한다.
 *
 * 상태 변경은 main thread에서 일어나야 한다(controller가 platform 콜백을 그쪽으로 marshal한다).
 */
@Stable
class TossPaymentWidget internal constructor(
    internal val controller: PlatformWebViewController,
    private val config: PaymentWidgetConfig,
    amount: PaymentAmount,
    private val renderOptions: RenderOptions,
    private val evaluate: (String) -> Unit = controller::evaluate,
) {
    private val _status = MutableStateFlow(WidgetStatus.LOADING)
    val status: StateFlow<WidgetStatus> = _status.asStateFlow()

    private val _agreedRequiredTerms = MutableStateFlow(false)

    /**
     * 구매자가 필수 약관에 모두 동의했는지. JS SDK는 동의가 바뀔 때만 알려주므로, 약관이 처음부터 체크된
     * 채 렌더링돼도 구매자가 건드리기 전에는 false다. 결제창에서 돌아와 다시 렌더링할 때도 false로 돌아간다.
     */
    val agreedRequiredTerms: StateFlow<Boolean> = _agreedRequiredTerms.asStateFlow()

    private val _selectedMethod = MutableStateFlow<SelectedPaymentMethod?>(null)
    val selectedMethod: StateFlow<SelectedPaymentMethod?> = _selectedMethod.asStateFlow()

    /** JS가 구동하는 콘텐츠 높이(px, 첫 render 전까지는 0). */
    private val _heightPx = MutableStateFlow(0)
    val heightPx: StateFlow<Int> = _heightPx.asStateFlow()

    /** 페이지가 다시 로드돼도 유지해야 하는 최신 금액. */
    private var currentAmount = amount

    /** 지금 페이지에 적용된 금액. */
    private var appliedAmount: PaymentAmount? = null

    // 수집자가 값을 넘겨받는 순간 취소되면 그 값은 버려지므로 다시 넣는다.
    private val _unclaimedSuccesses: Channel<PaymentResult.UnverifiedSuccess> =
        Channel(Channel.UNLIMITED, onUndeliveredElement = { publishUnclaimed(it) })

    /**
     * [requestPayment]를 호출한 coroutine이 결과를 받기 전에 취소돼, 돌려줄 곳이 없는 성공 결과.
     * 구매자는 결제 인증을 마쳤을 수 있으므로, [requestPayment]의 성공과 똑같이 서버로 보내 확인한다.
     *
     * 수집하기 전에 도착한 결과도 보관했다가 전달한다. 각 결과는 수집자 하나에만 한 번 전달되므로
     * 한 곳에서만 수집한다. 위젯이 dispose된 뒤에는 결과를 받지 못한다.
     */
    val unclaimedSuccesses: Flow<PaymentResult.UnverifiedSuccess> = _unclaimedSuccesses.receiveAsFlow()

    private class PendingRequest(val orderId: String) {
        val completion = CompletableDeferred<PaymentResult>()
        var result: PaymentResult? = null
            private set

        fun complete(result: PaymentResult) {
            this.result = result
            completion.complete(result)
        }
    }

    private var pending: PendingRequest? = null

    /** 이미 앱에 전달한 성공. 페이지가 같은 결과를 다시 보내도 두 번 알리지 않는다. */
    private val reportedPaymentKeys = mutableSetOf<String>()

    /** deprecated split shim들이 단일 WebView를 이중으로 mount하지 않도록 하는 one-shot 가드. */
    private var primaryClaimed = false

    internal fun start() {
        controller.mount(
            onMessage = { raw -> handleMessage(raw) },
            onStatus = { s -> if (s == WidgetStatus.FAILED) onWidgetFailed() else _status.value = s },
            onPageReady = { renderPage() },
        )
    }

    /** 페이지(+동기 JS SDK script)가 로드된 뒤에야 JS를 evaluate할 수 있다. */
    internal fun renderPage() {
        // 페이지마다 JS 세션이 새로 시작된다. 이전 페이지에 보낸 요청에는 답이 오지 않고, 약관 동의와
        // 결제수단 선택도 처음 상태로 돌아간다.
        failPending("PAGE_RELOADED", "Widget page reloaded before payment resolved")
        _agreedRequiredTerms.value = false
        _selectedMethod.value = null
        evaluate(HostCommand.Init(config).toJs())
        // agreement는 renderPaymentMethods 안에 접혀 있다 — 하나의 JS 세션.
        evaluate(HostCommand.RenderPaymentMethods(currentAmount, renderOptions).toJs())
        appliedAmount = currentAmount
    }

    /** 첫 composable만 claim 성공, 이후 shim은 false. */
    internal fun claimPrimarySurface(): Boolean {
        if (primaryClaimed) return false
        primaryClaimed = true
        return true
    }

    internal fun dispose() {
        failPending("DISPOSED", "Widget disposed before payment resolved")
        // READY로 남으면 dispose 뒤의 requestPayment가 응답할 WebView 없이 영원히 기다린다.
        _status.value = WidgetStatus.LOADING
        primaryClaimed = false
        controller.dispose()
    }

    /**
     * 금액을 갱신한다(예: coupon 적용 후). [WidgetStatus.READY]가 아니면 준비된 뒤에 적용하고, 결제창에서
     * 돌아와 위젯을 다시 렌더링할 때도 유지한다.
     */
    fun updateAmount(amount: PaymentAmount, description: String? = null) {
        currentAmount = amount
        if (_status.value == WidgetStatus.READY) applyAmount(description)
    }

    private fun applyAmount(description: String? = null) {
        evaluate(HostCommand.UpdateAmount(currentAmount, description).toJs())
        appliedAmount = currentAmount
    }

    private fun onRendered() {
        // 렌더링하는 동안 바뀐 금액.
        if (appliedAmount != null && appliedAmount != currentAmount) applyAmount()
        _status.value = WidgetStatus.READY
    }

    fun getSelectedPaymentMethod(): SelectedPaymentMethod? = _selectedMethod.value

    /**
     * 선택된 method로 결제를 트리거하고 JS bridge가 resolve할 때까지 suspend한다.
     * [WidgetStatus.READY] 이전 호출은 throw하지 않고 [TossPaymentError.Configuration]으로 실패한다.
     *
     * 결제 중 위젯이 실패하거나 dispose되면 [PaymentResult.Failure]로 끝난다.
     *
     * 결제창이 위젯 자리를 대신하는 동안 [status]는 [WidgetStatus.LOADING]이고, 결과가 오면 위젯을 다시
     * 렌더링한 뒤 [WidgetStatus.READY]로 돌아온다.
     *
     * 호출한 coroutine이 취소돼도 열린 결제창은 닫히지 않는다. 구매자가 그 창에서 결제를 마치면 성공은
     * [unclaimedSuccesses]로 전달된다.
     *
     * NOTE: [PaymentResult.UnverifiedSuccess]는 확정 결제가 아니다 — 이행 전 server-side 확인 필수
     * (paymentKey + orderId + amount → /v1/payments/confirm).
     */
    suspend fun requestPayment(order: PaymentOrder): PaymentResult {
        val request = PendingRequest(order.orderId)
        try {
            // `pending` 접근을 모두 Main에 가둬 결과 전달(controller의 main scope)과 race하지 않게 한다.
            return withContext(Dispatchers.Main.immediate) {
                when {
                    pending != null -> rejected("A payment request is already in progress.", order.orderId)
                    _status.value != WidgetStatus.READY -> rejected(
                        "Widget is not ready (status=${_status.value}); render must finish before requestPayment.",
                        order.orderId,
                    )
                    else -> {
                        pending = request
                        evaluate(HostCommand.RequestPayment(order).toJs())
                        request.completion.await()
                    }
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable + Dispatchers.Main.immediate) { abandon(request) }
            throw e
        }
    }

    private fun rejected(message: String, orderId: String): PaymentResult =
        PaymentResult.Failure(TossPaymentError.Configuration("NO_ACTIVE_PAYMENT_REQUEST", message, orderId))

    private fun abandon(request: PendingRequest) {
        if (pending === request) pending = null
        // 결과가 정해진 직후 취소되면 await가 결과를 버리고 throw한다.
        (request.result as? PaymentResult.UnverifiedSuccess)?.let(::publishUnclaimed)
    }

    private fun failPending(code: String, message: String) {
        val request = pending ?: return
        pending = null
        request.complete(PaymentResult.Failure(TossPaymentError.from(code, message, request.orderId)))
    }

    private fun onWidgetFailed(code: String? = null, message: String? = null) {
        _status.value = WidgetStatus.FAILED
        failPending(code ?: "WIDGET_FAILED", message ?: "Widget failed before payment resolved")
    }

    internal fun handleMessage(raw: String) {
        val msg = runCatching { Bridge.json.decodeFromString(GuestMessage.serializer(), raw) }.getOrNull()
            ?: return
        val p = msg.payload
        when (msg.event) {
            GuestEvent.READY -> onRendered()
            GuestEvent.FAILED -> onWidgetFailed(p?.code, p?.message)
            GuestEvent.HEIGHT -> p?.height?.let { _heightPx.value = it.toInt() }
            GuestEvent.AGREEMENT -> _agreedRequiredTerms.value = p?.agreedRequiredTerms ?: false
            GuestEvent.METHOD_CHANGE -> _selectedMethod.value = p?.methodType?.let {
                SelectedPaymentMethod(it, p.method ?: it, p.easyPay)
            }
            GuestEvent.PAYMENT_SUCCESS -> deliverResult(
                p?.orderId,
                PaymentResult.UnverifiedSuccess(
                    paymentKey = p?.paymentKey.orEmpty(),
                    orderId = p?.orderId.orEmpty(),
                    amount = p?.amount ?: 0L,
                    additionalParameters = p?.additionalParameters ?: emptyMap(),
                ),
            )
            GuestEvent.PAYMENT_FAIL -> deliverResult(
                p?.orderId,
                PaymentResult.Failure(
                    TossPaymentError.from(
                        code = p?.code ?: "UNKNOWN",
                        message = p?.message.orEmpty(),
                        orderId = p?.orderId,
                    ),
                ),
            )
        }
    }

    private fun deliverResult(orderId: String?, result: PaymentResult) {
        if (result is PaymentResult.UnverifiedSuccess && !reportedPaymentKeys.add(result.paymentKey)) return
        // 취소한 요청의 결과가 뒤늦게 올 수 있다. orderId가 없으면 구분할 수 없으므로 대기 중인 요청의 것으로 본다.
        val request = pending?.takeIf { orderId == null || orderId == it.orderId }
        if (request != null) {
            pending = null
            request.complete(result)
        } else if (result is PaymentResult.UnverifiedSuccess) {
            publishUnclaimed(result)
        }
    }

    private fun publishUnclaimed(success: PaymentResult.UnverifiedSuccess) {
        _unclaimedSuccesses.trySend(success)
    }
}
