# ADR-CVM-012: Loading every class of ours on an Android emulator, once a night and on main

## Status

Proposed 2026-12-06. The owner, through the manager session, set when it runs
and that it blocks nothing. Written by the mobile-android session for #149.

## Context

- The app's tests run on the laptop's Java, and Robolectric runs Android code on
  that same Java. Neither sees where Android itself differs.
- #147 was such a difference. Android compiles regular expressions with ICU,
  which refuses the `(?U)` flag the laptop's Java accepts. A pattern using it
  passed every test, then crashed the text-message receiver on a phone's first
  message, and the message was lost.
- Since #147 a check reads the sources for that one flag
  (`tests/test_android_regex.py`, extended to Java in #149). It finds only what
  it was written for. The next difference will be another one.
- A class's static set-up runs when the class is loaded, and that is where
  Kotlin compiles an `object`'s patterns. So loading every class of ours once,
  on real Android, finds any of them that Android refuses.
- GitHub's Linux runners can start an Android emulator with hardware
  acceleration (KVM). Starting one and running a test takes a few minutes, against
  about five for the whole of today's `android` job.
- The owner wants quick checks on each pull request, and heavy runs once, at
  night or on main.

## Options considered

- **(a) Do nothing more than the source scan.** It costs nothing, and it catches
  the one fault already seen. Not taken: it cannot catch the next kind.
- **(b) An emulator job on every pull request, required to merge.** It catches a
  fault before it reaches main. Not taken: it adds minutes and a slow, sometimes
  flaky emulator start to every change, against the owner's wish for quick
  checks.
- **(c) An emulator job at night, on every push to main, and by hand, not
  required.** **Taken.** A fault reaches main but is seen within the day, before
  it reaches a phone, if no one installs from main first.
- **(d) A device farm**, such as Firebase Test Lab, with real phones. Not taken:
  it needs an account, a secret in CI and a bill, for a test an emulator can
  run.
- **(e) Run it on the owner's phone.** Not taken: nothing is installed there
  without the owner's yes, and it is not always attached.

## Decision

A test under `app/src/androidTest`, `EveryClassLoadsTest`, lists every class in
the app's own package from the installed app and loads each one. Any class that
fails to load fails the test, with its name and the reason. The app is built
with every plugin (`-PcvPlugins=all`), so every plugin's rules are among them.
The workflow `.github/workflows/android-load.yml` runs it on an API 35
emulator at night, on each push to main and by hand. It is not a required
check. It starts the emulator with ReactiveCircus/android-emulator-runner
v2.38.0, licensed Apache-2.0. The action is pinned to commit
`a421e43855164a8197daf9d8d40fe71c6996bb0d`, which is the commit that the
annotated tag v2.38.0 points to upstream, read from GitHub on 2026-12-06.

## Consequences

- **A fault can reach main.** A pull request is not held back by it. The night
  run or the push to main shows it red, at the latest the next morning. Anyone
  building for a phone from main should look at main's latest run first.
- **A red run opens an issue.** GitHub mails a failed scheduled run only to
  whoever last edited its schedule. So a failed run at night or on main opens
  an issue in this repository, or comments on the one already open. The owner
  and the manager see it there. A run started by hand opens none, since whoever
  started it is watching. A second job does this, and only it may write issues.
  It runs only after a failure, and uses no action of anyone else's, so the
  third parties' actions in the job that loads the classes never hold a token
  that can write anything.
- **Every class's static set-up runs in the test.** Loading a class runs it, so
  static set-up must stay free of side effects: no file, network, preference or
  system call there. A class that needs one does it on first use instead.
- **Runs on main are never cut short** (the owner's rule, pinned in
  `tests/test_workflow_concurrency.py`). So two pushes close together each run
  in full, side by side.
- **A third party's code runs in CI.** The action is pinned to a commit, so a
  changed tag changes nothing here. Moving to a newer version means checking
  its tag against its commit again, as above.
- **The emulator image is not checked against our checksums.** Google's
  `sdkmanager` downloads it and checks it against Google's own list, outside
  `gradle/verification-metadata.xml`.
- **The class list uses `DexFile`,** which Android deprecated for loading code.
  It still lists classes on API 35. The test checks that the list holds the
  app's `App` class and each picked plugin's `Entry` class, which may sit in
  different dex files. So if a later Android drops `DexFile`, or a dex file goes
  missing from the list, the test fails rather than passing on a short list.
- **Loading is not running.** A fault that shows only when a method runs, not
  when its class loads, is still missed. This catches the kind #147 was, and no
  more.
- **No time cap is set on the test.** The action bounds its own wait for the
  emulator to start. GitHub's six-hour ceiling for any job is the only other
  bound.

## Related

- [ADR-CVM-004](ADR-CVM-004-measuring-the-apps-code-health.md): the checks each
  pull request runs.
- [ADR-CVM-007](ADR-CVM-007-modules-each-install-picks.md): why the build picks
  its plugins, and `all`.
- #147, the fault that started this; #149, this test.
