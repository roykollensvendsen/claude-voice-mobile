r"""The phone's code never uses a regex flag that Android's engine refuses.

On the JVM, ``(?U)`` makes ``\s`` and its kin match all of Unicode. Android compiles
patterns with ICU, which refuses that flag, so a pattern using it passes every test
off the phone and then throws the first time the phone loads the class. That is how
the first run of the text-message receiver on a phone crashed and lost its message.
"""

import os
import pathlib
import re

ROOT = pathlib.Path(__file__).parent.parent
REFUSED = re.compile(r"\(\?[a-zA-Z]*U[a-zA-Z]*[):]|UNICODE_CHARACTER_CLASS")


def _main_sources(root: pathlib.Path = ROOT) -> list[pathlib.Path]:
    """Kotlin and Java under any src/main: both reach Android's ICU engine on the phone (#149).

    The walk never enters a build folder, at the top or in a module, nor a hidden one such as
    .git or .venv: nothing there ships, and a fresh Gradle home under build/ is large.
    """
    found = []
    for folder, children, files in os.walk(root):
        children[:] = [c for c in children if c != "build" and not c.startswith(".")]
        parts = pathlib.Path(folder).relative_to(root).parts
        if any(parts[i : i + 2] == ("src", "main") for i in range(len(parts))):
            found += [pathlib.Path(folder) / f for f in files if f.endswith((".kt", ".java"))]
    return sorted(found)


def test_no_code_on_the_phone_uses_a_flag_android_refuses() -> None:
    found = [
        f"{p.relative_to(ROOT)}:{n}"
        for p in _main_sources()
        for n, line in enumerate(p.read_text(encoding="utf-8").splitlines(), 1)
        if REFUSED.search(line)
    ]
    assert found == []


def test_the_check_finds_the_flag_in_its_forms() -> None:
    for line in ['Regex("(?U)\\\\s+")', 'Regex("(?iU)x")', "Pattern.UNICODE_CHARACTER_CLASS"]:
        assert REFUSED.search(line), line
    assert not REFUSED.search('Regex("(?i)x")')


def test_the_scan_reads_java_sources_too_and_never_build_output(tmp_path: pathlib.Path) -> None:
    # Java on the phone goes through the same ICU engine, so a Java source is scanned too (#149).
    names = ["a/src/main/kotlin/K.kt", "a/src/main/java/J.java", "a/build/src/main/java/Gen.java"]
    # A build folder at the top too, where a fresh Gradle home is kept (CONTRIBUTING.md).
    for name in [*names, "build/home/src/main/kotlin/Cached.kt"]:
        (tmp_path / name).parent.mkdir(parents=True, exist_ok=True)
        (tmp_path / name).write_text("", encoding="utf-8")
    found = [p.relative_to(tmp_path).as_posix() for p in _main_sources(tmp_path)]
    assert found == ["a/src/main/java/J.java", "a/src/main/kotlin/K.kt"]
