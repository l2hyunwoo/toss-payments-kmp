#!/usr/bin/env python3
"""Check payment request delivery in TossPaymentWidget with TLC 1.7.4."""
import argparse, hashlib, os, re, shutil, subprocess, sys, tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
SHA256 = '936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88'
RULES = {
    'CancelledDoesNotBlock': 'a cancelled caller does not block the next request',
    'DisposedWidgetHasNoWaiter': 'a disposed widget leaves no request waiting',
    'FailedWidgetHasNoWaiter': 'a FAILED widget leaves no request waiting',
    'WaitingRequestCanEnd': 'something can still answer or end every waiting request',
    'ResultMatchesRequest': 'a request only receives the result of its own order',
    'SuccessReportedOnce': 'the app is told about every delivered success exactly once',
}
BEHAVIORS = ['ReleaseOnCancel', 'FailWaiting', 'RejectDisposed', 'MatchOrder', 'AcceptUnnamed', 'FailUrlHasOrder',
             'PublishLate', 'PublishOnCancel', 'ReportOnce', 'TrackHost', 'EndOnReload']
# Behaviors to remove, and the rule that must then break.
DEFECTS = [
    ('ReleaseOnCancel', 'CancelledDoesNotBlock'), ('FailWaiting', 'FailedWidgetHasNoWaiter'),
    ('RejectDisposed', 'DisposedWidgetHasNoWaiter'), ('MatchOrder', 'ResultMatchesRequest'),
    ('FailUrlHasOrder', 'ResultMatchesRequest'), ('AcceptUnnamed,FailUrlHasOrder', 'WaitingRequestCanEnd'),
    ('TrackHost', 'WaitingRequestCanEnd'), ('EndOnReload', 'WaitingRequestCanEnd'),
    ('PublishLate', 'SuccessReportedOnce'), ('PublishOnCancel', 'SuccessReportedOnce'), ('ReportOnce', 'SuccessReportedOnce'),
]
STEPS = {
    'Request': 'requestPayment(order) is called',
    'Resume': 'the caller resumes with its result',
    'Cancel': 'the caller coroutine is cancelled before it resumes',
    'PageLeaves': 'the payment page replaces the widget page',
    'DeliverReady': 'the reloaded widget page is ready',
    'PageAnswers': 'the page produces a result for the order',
    'PageAnswersAgain': 'the page produces a second result for the same order',
    'PageFails': 'the page fails to load, or posts "failed"',
    'DeliverFailed': 'status becomes FAILED',
    'DeliverResult': 'handleMessage passes a result to deliverResult',
    'Dispose': 'dispose() runs',
}

def check(jar, out, name, rule, removed, repeats):
    cfg = out / f'{name}-{rule}.cfg'
    on = lambda flag: 'TRUE' if flag else 'FALSE'
    cfg.write_text('\n'.join(['SPECIFICATION Spec', 'CONSTANTS', '  Orders = {A, B}', f'  PageRepeats = {on(repeats)}',
                              '  UnnamedFail = TRUE', *(f'  {f} = {on(f not in removed)}' for f in BEHAVIORS), f'INVARIANT {rule}']) + '\n')
    # TLC unpacks its standard modules into the temp directory; parallel runs must not share it.
    tmp = out / f'{cfg.stem}-tmp'
    tmp.mkdir()
    run = subprocess.run([os.environ.get('JAVA', 'java'), f'-Djava.io.tmpdir={tmp}', '-XX:+UseParallelGC', '-cp', str(jar), 'tlc2.TLC', '-deadlock', '-workers', '1',
                          '-metadir', str(out / cfg.stem), '-config', str(cfg), str(out / 'PaymentRequest.tla')],
                         cwd=out, capture_output=True, text=True)
    log = run.stdout + run.stderr
    (out / f'{cfg.stem}.log').write_text(log)
    if run.returncode not in (0, 12):
        return 2, f'TOOL ERROR {rule}: see {out / cfg.stem}.log'
    if run.returncode == 0:
        states = re.findall(r'(\d[\d,]*) distinct states found, 0 states left', log)
        return 0, f'HOLDS  {rule}: {RULES[rule]} ({states[-1]} states)'
    lines, before = [f'BREAKS {rule}: {RULES[rule]}'], {}
    for number, action, body in re.findall(r'^State (\d+): <(\w+)[^\n]*>\n(.*?)(?=^State |^\d+ states|\Z)', log, re.M | re.S):
        state = {k: ' '.join(v.split()) for k, v in re.findall(r'/\\ (\w+) = (.*?)(?=\n/\\|\Z)', body.strip(), re.S)}
        if action in STEPS:
            lines.append(f'    {int(number) - 1}. {STEPS[action]}')
            lines += [f'       {k} = {state[k]}' for k in state if state[k] != before.get(k)]
        before = state
    return 1, '\n'.join(lines)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--without', default='', help='remove behaviors, comma-separated: ' + ', '.join(BEHAVIORS))
    parser.add_argument('--self-test', action='store_true', help='remove each behavior and require its rule to break')
    args = parser.parse_args()
    removed = [name for name in args.without.split(',') if name]
    if set(removed) - set(BEHAVIORS):
        parser.error(f'unknown behavior in {removed}')
    jar = Path(os.environ.get('TLA2TOOLS', '~/.cache/tlaplus/tla2tools-1.7.4.jar')).expanduser().resolve()
    if not jar.is_file() or hashlib.sha256(jar.read_bytes()).hexdigest() != SHA256:
        print('Put the TLC 1.7.4 jar at ~/.cache/tlaplus/tla2tools-1.7.4.jar or set TLA2TOOLS. SKILL.md has the URL and SHA-256.', file=sys.stderr)
        return 2
    out = Path(tempfile.mkdtemp(prefix='verify-payment-request-'))
    print(f'Results: {out}')
    shutil.copy(HERE / 'PaymentRequest.tla', out)  # TLC reads the cfg from the module's directory
    worst = 0
    with ThreadPoolExecutor(6) as pool:
        if args.self_test:
            jobs = [pool.submit(check, jar, out, f'defect{i}', rule, names.split(','), True) for i, (names, rule) in enumerate(DEFECTS)]
            codes = []
            for (names, _), job in zip(DEFECTS, jobs):
                code, text = job.result()
                codes.append(code)
                print(f'without {names}: {text.splitlines()[0]}')
            print('Every removed behavior broke its rule.' if set(codes) == {1} else 'A removed behavior was not detected.')
            return 2 if 2 in codes else 0 if set(codes) == {1} else 1
        print(f'Removed from the model: {", ".join(removed) or "nothing (current code)"}')
        for title, name, repeats in (('Page answers each order once', 'once', False),
                                     ('Page may answer an order twice (not confirmed for the real SDK)', 'twice', True)):
            print(f'\n## {title}')
            for code, text in pool.map(lambda rule: check(jar, out, name, rule, removed, repeats), RULES):
                print(text)
                worst = max(worst, code)
    return worst

if __name__ == '__main__':
    try:
        sys.exit(main())
    except (OSError, ValueError, IndexError, KeyError) as error:
        print(f'verification error: {error}', file=sys.stderr)
        sys.exit(2)
