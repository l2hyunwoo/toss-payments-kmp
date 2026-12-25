---- MODULE PaymentRequest ----
\* TossPaymentWidget.requestPayment/deliverResult/abandon/dispose, starting from a READY widget.
\* Everything here runs on Main, so each Main task is one action.
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS Orders,
          \* Environment.
          PageRepeats,       \* the page may post a second result for one order
          UnnamedFail,       \* a fail redirect may arrive without the orderId query
          \* Behavior of the code. The runner turns one off to show that a rule needs it.
          ReleaseOnCancel,   \* abandon() clears pending
          FailWaiting,       \* FAILED ends the waiting request
          RejectDisposed,    \* dispose() leaves READY, so later requests are rejected
          MatchOrder,        \* a named result only completes the request with the same orderId
          AcceptUnnamed,     \* a result without orderId goes to the waiting request
          FailUrlHasOrder,   \* the fail URL carries our own order id
          PublishLate,       \* a success without a waiting request goes to unclaimedSuccesses
          PublishOnCancel,   \* a success that was set but not yet returned goes there on cancel
          TrackHost,         \* the status leaves READY while the payment page replaces the widget page,
                             \* and a result brings the widget page back
          EndOnReload,       \* a new widget page ends a request sent to the old one
          ReportOnce         \* a success that was already reported is dropped
\* host: the WebView shows the widget page, which is the only page that can accept a request.
VARIABLES status, disposed, pending, req, result, page, host, msgs, reported, published
vars == <<status, disposed, pending, req, result, page, host, msgs, reported, published>>
None == "none"
NoResult == [kind |-> None, order |-> None]
Init == /\ status = "READY" /\ disposed = FALSE /\ pending = None /\ msgs = <<>>
        /\ req = [o \in Orders |-> "new"] /\ result = [o \in Orders |-> NoResult]
        /\ page = [o \in Orders |-> "closed"] /\ host = TRUE /\ reported = {} /\ published = <<>>

Request(o) ==
  /\ req[o] = "new"
  /\ IF status # "READY" \/ pending # None \/ (RejectDisposed /\ disposed)
     THEN req' = [req EXCEPT ![o] = "rejected"] /\ UNCHANGED <<pending, page>>
     ELSE /\ req' = [req EXCEPT ![o] = "waiting"] /\ pending' = o
          /\ page' = IF disposed \/ ~host THEN page ELSE [page EXCEPT ![o] = "open"]
  /\ UNCHANGED <<status, disposed, result, host, msgs, reported, published>>
\* "done": the deferred is complete but the caller has not resumed, so a cancel still wins.
Resume(o) ==
  /\ req[o] = "done" /\ req' = [req EXCEPT ![o] = "returned"]
  /\ UNCHANGED <<status, disposed, pending, result, page, host, msgs, reported, published>>
Cancel(o) ==
  /\ req[o] \in {"waiting", "done"} /\ req' = [req EXCEPT ![o] = "cancelled"]
  /\ pending' = IF ReleaseOnCancel /\ pending = o THEN None ELSE pending
  /\ published' = IF PublishOnCancel /\ result[o].kind = "success" THEN Append(published, result[o].order) ELSE published
  /\ UNCHANGED <<status, disposed, result, page, host, msgs, reported>>

\* order: the order the page worked on; named: whether the message says so.
Event(kind) == [kind |-> kind, order |-> None, named |-> FALSE]
Results(o) == {[kind |-> "success", order |-> o, named |-> TRUE], [kind |-> "fail", order |-> o, named |-> TRUE]}
              \cup (IF UnnamedFail /\ ~FailUrlHasOrder THEN {[kind |-> "fail", order |-> o, named |-> FALSE]} ELSE {})
Closed == [o \in Orders |-> "closed"]
\* The payment page replaces the widget page and every other payment on it.
PageLeaves(o) ==
  /\ ~disposed /\ host /\ page[o] = "open" /\ host' = FALSE
  /\ page' = [Closed EXCEPT ![o] = "open"]
  /\ status' = IF TrackHost THEN "LOADING" ELSE status
  /\ UNCHANGED <<disposed, pending, req, result, msgs, reported, published>>
\* From the payment page the answer is a redirect, and the widget page is loaded again behind it.
PageAnswers(o) ==
  /\ ~disposed /\ page[o] = "open"
  /\ \E m \in Results(o): msgs' = IF ~host /\ TrackHost THEN msgs \o <<m, Event("ready")>> ELSE Append(msgs, m)
  /\ page' = IF host THEN [page EXCEPT ![o] = "answered"] ELSE Closed
  /\ host' = (host \/ TrackHost)
  /\ UNCHANGED <<status, disposed, pending, req, result, reported, published>>
PageAnswersAgain(o) ==
  /\ PageRepeats /\ ~disposed /\ page[o] = "answered" /\ \E m \in Results(o): msgs' = Append(msgs, m)
  /\ page' = [page EXCEPT ![o] = "closed"]
  /\ UNCHANGED <<status, disposed, pending, req, result, host, reported, published>>
\* A main-frame load error or a "failed" message. The old page may survive and still answer.
PageFails ==
  /\ ~disposed /\ status # "FAILED" /\ \A i \in 1..Len(msgs): msgs[i].kind # "failed"
  /\ msgs' = Append(msgs, Event("failed")) /\ page' \in {page, Closed}
  /\ UNCHANGED <<status, disposed, pending, req, result, host, reported, published>>

EndWaiting(end) ==
  IF end /\ pending # None
  THEN /\ req' = [req EXCEPT ![pending] = IF @ = "waiting" THEN "done" ELSE @]
       /\ result' = [result EXCEPT ![pending] = [kind |-> "fail", order |-> pending]] /\ pending' = None
  ELSE UNCHANGED <<req, result, pending>>
DeliverFailed ==
  /\ msgs # <<>> /\ Head(msgs).kind = "failed" /\ msgs' = Tail(msgs) /\ status' = "FAILED"
  /\ EndWaiting(FailWaiting) /\ UNCHANGED <<disposed, page, host, reported, published>>
\* onPageReady of the reloaded page, then "ready" after it rendered.
DeliverReady ==
  /\ msgs # <<>> /\ Head(msgs).kind = "ready" /\ msgs' = Tail(msgs) /\ status' = "READY"
  /\ EndWaiting(EndOnReload) /\ UNCHANGED <<disposed, page, host, reported, published>>
DeliverResult ==
  /\ msgs # <<>> /\ Head(msgs).kind \in {"success", "fail"} /\ msgs' = Tail(msgs)
  /\ LET m == Head(msgs)
         success == m.kind = "success"
         repeated == ReportOnce /\ success /\ m.order \in reported
         mine == pending # None /\ (~MatchOrder \/ (IF m.named THEN m.order = pending ELSE AcceptUnnamed))
         reaches == mine /\ req[pending] = "waiting"
     IN IF repeated THEN UNCHANGED <<req, result, pending, reported, published>>
        ELSE /\ req' = IF reaches THEN [req EXCEPT ![pending] = "done"] ELSE req
             /\ result' = IF reaches THEN [result EXCEPT ![pending] = [kind |-> m.kind, order |-> m.order]] ELSE result
             /\ pending' = IF mine THEN None ELSE pending
             /\ reported' = IF success THEN reported \cup {m.order} ELSE reported
             /\ published' = IF success /\ ~reaches /\ PublishLate THEN Append(published, m.order) ELSE published
  /\ UNCHANGED <<status, disposed, page, host>>
Dispose ==
  /\ ~disposed /\ disposed' = TRUE /\ msgs' = <<>> /\ page' = [o \in Orders |-> "closed"]
  /\ EndWaiting(TRUE) /\ UNCHANGED <<status, host, reported, published>>
Next == \/ \E o \in Orders: Request(o) \/ Resume(o) \/ Cancel(o) \/ PageLeaves(o) \/ PageAnswers(o)
                              \/ PageAnswersAgain(o)
        \/ PageFails \/ DeliverFailed \/ DeliverReady \/ DeliverResult \/ Dispose
Spec == Init /\ [][Next]_vars

ResultMatchesRequest == \A o \in Orders: result[o].order \in {None, o}
CancelledDoesNotBlock == pending # None => req[pending] # "cancelled"
NoWaiter == \A o \in Orders: req[o] # "waiting"
DisposedWidgetHasNoWaiter == disposed => NoWaiter
FailedWidgetHasNoWaiter == status = "FAILED" => NoWaiter
\* Something is still open that will answer the request, or that will bring back the page and end it.
WaitingRequestCanEnd ==
  \A o \in Orders: (msgs = <<>> /\ req[o] = "waiting" /\ ~disposed)
    => page[o] = "open" \/ (TrackHost /\ ~host /\ \E p \in Orders: page[p] = "open")
\* How often the app is told about a success of order o: by requestPayment, or by unclaimedSuccesses.
Times(o) == Cardinality({r \in Orders: result[r] = [kind |-> "success", order |-> o] /\ req[r] \in {"done", "returned"}})
            + Cardinality({i \in 1..Len(published): published[i] = o})
SuccessReportedOnce == \A o \in reported: Times(o) = 1
====
