---
name: verify-payment-request
description: requestPayment 결과 전달을 검사한다. TossPaymentWidget의 pending 처리, dispose, 메시지 처리, 페이지의 requestPayment, 성공·실패 redirect 파싱을 바꿀 때 사용한다.
---

# 결제 요청은 자기 결과를 받고 끝난다

`requestPayment`를 부른 쪽은 자기 주문의 결과를 받거나 실패로 끝나야 한다. 다음 요청을 막거나, 다른 주문의 결과를 받거나, 끝없이 기다리면 안 된다.
위젯에 도착한 성공 결과는 `requestPayment`나 `unclaimedSuccesses` 중 한 곳으로 정확히 한 번 전달된다.

## 커버

| 파일 | 심볼 | 성질 |
|---|---|---|
| tosspayments/src/commonMain/kotlin/io/github/l2hyunwoo/tosspayments/TossPaymentWidget.kt | requestPayment, abandon, deliverResult, failPending, onWidgetFailed, renderPage, onRendered, dispose, handleMessage, unclaimedSuccesses | 대기 중인 요청 하나를 만들고 끝낸다 |
| tosspayments/src/commonMain/kotlin/io/github/l2hyunwoo/tosspayments/Bridge.kt | Bridge, HostCommand, GuestMessage, RedirectParser | 실패 URL에 실은 orderId, 결과 메시지와 redirect 해석 |
| tosspayments/src/commonMain/composeResources/files/toss_widget.html | requestPayment | 주문마다 결과를 보내는 페이지 코드 |
| tosspayments/src/androidMain/kotlin/io/github/l2hyunwoo/tosspayments/PlatformWebViewController.android.kt | evaluate, dispose, deliver, handleUrl, onReceivedError, onPageStarted, returnToHostPage | 메시지를 Main에서 순서대로 전달하고, 해제 뒤에는 버린다 |
| tosspayments/src/iosMain/kotlin/io/github/l2hyunwoo/tosspayments/PlatformWebViewController.ios.kt | evaluate, dispose, deliver, NavDelegate, isInterruption | 위와 같다. 중단된 navigation은 실패로 보지 않는다 |

- sync: fbd1081

## 실행

필요한 도구는 Python 3, Java 11 이상, TLC 1.7.4다. jar를 `~/.cache/tlaplus/tla2tools-1.7.4.jar`에 두거나 `TLA2TOOLS`로 경로를 지정한다. 실행기가 SHA-256을 확인한다.

- URL: https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar
- SHA-256: `936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88`

저장소 루트에서 실행한다. 각각 몇 초 걸린다.

```sh
python3 .agents/skills/verify-payment-request/run.py              # 현재 코드
python3 .agents/skills/verify-payment-request/run.py --self-test  # 동작을 하나씩 빼면 규칙이 깨져야 한다
python3 .agents/skills/verify-payment-request/run.py --without MatchOrder   # 반례 경로 보기
```

앞의 두 명령은 종료 코드 0이어야 한다. 모델은 코드를 자동으로 읽지 않는다. 실제 위젯의 동작은 `TossPaymentWidgetTest`가 확인하므로 함께 실행한다.

```sh
./gradlew :tosspayments:iosSimulatorArm64Test
```

모델과 단위 테스트는 실제 SDK를 쓰지 않는다. URL 형식이나 페이지 이동을 바꿨으면 샘플 앱에서 결제창 열기, 취소, 재시도를 직접 확인한다(공개 테스트 키라 결제되지 않는다).

## 판독

종료 코드는 0 유지, 1 파손, 2 도구 오류다. `HOLDS`는 규칙 유지, `BREAKS`는 파손이며 그 아래에 가장 짧은 경로와 단계마다 바뀐 변수가 나온다. `--self-test`에서는 `BREAKS`가 정상이므로 마지막 줄과 종료 코드를 본다.
`result[B].order = A`는 B가 A의 결과를 받았다는 뜻이고, `published`는 `unclaimedSuccesses`로 보낸 주문, `msgs`의 `named = FALSE`는 orderId가 없는 결과다. 전체 로그는 첫 줄에 나온 폴더에 있다.
결과는 두 묶음이다. 페이지가 한 주문에 결과를 두 번 보낼 수 있는지는 실제 SDK에서 확인하지 못했으므로, 두 번째 묶음의 파손은 그 가정에서만 성립한다.

| 모델 단계 | 코드 |
|---|---|
| Request | `requestPayment`의 `when` |
| Resume | `request.completion.await()`가 값을 돌려줌 |
| Cancel | `requestPayment`의 `catch`에서 `abandon` |
| PageAnswers, PageAnswersAgain | toss_widget.html의 `requestPayment`, 또는 성공·실패 redirect 가로채기 |
| PageLeaves | 컨트롤러의 `onHostPage`가 false가 되고 `onStatus(LOADING)` |
| DeliverReady | `returnToHostPage` 뒤의 `renderPage`와 `"ready"` 이벤트(`onRendered`) |
| PageFails, DeliverFailed | 컨트롤러의 `onStatus(FAILED)`나 `"failed"` 이벤트, `onWidgetFailed` |
| DeliverResult | `handleMessage`에서 `deliverResult` |
| Dispose | `dispose` |

| 모델 상수 | 코드 | 빼면 깨지는 규칙 |
|---|---|---|
| ReleaseOnCancel | `abandon`이 `pending`을 비움 | CancelledDoesNotBlock |
| FailWaiting | `onWidgetFailed`가 `failPending`을 부름 | FailedWidgetHasNoWaiter |
| RejectDisposed | `dispose`가 상태를 `LOADING`으로 바꿈 | DisposedWidgetHasNoWaiter |
| MatchOrder | `deliverResult`의 orderId 비교 | ResultMatchesRequest |
| FailUrlHasOrder | `Bridge.failUrl` | ResultMatchesRequest |
| AcceptUnnamed | orderId가 없으면 대기 중인 요청의 결과로 봄 | FailUrlHasOrder까지 빼면 WaitingRequestCanEnd |
| TrackHost | 컨트롤러의 `onHostPage`, `returnToHostPage` | WaitingRequestCanEnd |
| EndOnReload | `renderPage`의 `failPending` | WaitingRequestCanEnd |
| PublishLate | `deliverResult`의 `else if` | SuccessReportedOnce |
| PublishOnCancel | `abandon`의 `publishUnclaimed` | SuccessReportedOnce |
| ReportOnce | `reportedPaymentKeys` | SuccessReportedOnce |

성공 결과는 서버가 승인하기 전에는 결제 완료가 아니다.

### Bound와 가정

- Bound: 서로 다른 주문 2개, 주문마다 요청 1회와 결과 최대 2개, 페이지 실패 1회, 해제 1회.
- 위젯은 READY에서 시작하고, 모든 단계는 Main에서 하나씩 실행된다. 한 주문의 성공은 결과가 두 번 와도 paymentKey가 같다고 본다.
- 결제창은 위젯 페이지를 대체하거나, 위젯 페이지를 그대로 두고 응답한다고 본다. 이동과 상태 변경은 한 단계로 본다. 실제로는 그 사이에 짧은 틈이 있다.
- 제외: 같은 orderId로 다시 요청하는 경우, 해제하면서 버려진 메시지, 페이지가 끝내 응답하지 않는 경우, `unclaimedSuccesses`를 수집하지 않거나 수집 중 취소되는 경우, 결제 앱 전환, 서버 승인.
- 통과는 이 모델과 bound만 덮는다.

## 갱신

1. sync 이후 커버 파일의 diff를 읽고, 코드에 맞춰 `PaymentRequest.tla`와 위 두 표를 고친다.
2. 통과시키려고 규칙이나 bound를 줄이지 않는다. 코드에서 동작이 빠졌으면 모델에서도 빼고 파손을 결함으로 보고한다.
3. 두 명령과 `TossPaymentWidgetTest`를 실행한다. 새 동작을 넣었으면 `run.py`의 `DEFECTS`와 테스트를 함께 추가한다.
4. 검사한 커밋으로 sync를 옮긴다.
