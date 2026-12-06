#!/usr/bin/env python3
"""Measure the app's code health for the bridge's code-health page.

Writes one levels.json in the keys claude-voice's scripts/ratchet.py writes, so the page
reads both repositories alike. Continuous integration runs it on every push to main and
keeps the file with that run as the artifact `quality-levels`; the numbers are never
committed. `test_budget` is always null: nothing caps the tests' time (ADR-CV-021).

Two keys are measured more narrowly than in claude-voice:

- `mutants` replaces `mutation`. In claude-voice `mutation` counts rules proven by a
  test, and this repository has no rule rows yet; `mutants` is Pitest's mutants caught,
  in :core, :plugin-api and each plugin's rules module only, because Pitest cannot run
  Android unit tests.
- `duplication` leaves out lines that say nothing on their own: imports, the package
  line, and lines of brackets only.
- `type_errors` counts Kotlin compiler warnings, because a build with a type error is
  red and never measured.

    python3 scripts/levels.py --out levels.json
"""

from __future__ import annotations

import argparse
import dataclasses
import json
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
# Every plugin is measured, the ones the default build leaves out too (ADR-CVM-007).
ALL_PLUGINS = "-PcvPlugins=all"
# Modules whose classes are all data-only, so Pitest makes no mutants there and writes no
# report. tests/test_levels.py checks each holds nothing else.
NO_MUTANTS: tuple[str, ...] = ()
PREFIX = "org.claudevoice.mobile"
BLOCK = 6  # lines in a row that count as a copied block, as in claude-voice
# Lines that say nothing on their own, left out of the copied-code measure.
NOISE = re.compile(r"^(?:import |package )|^[{}()\[\];,.]+$")
COMPLEXITY_RULE = "detekt.CyclomaticComplexMethod"
# A capability whose build file applies no Android plugin holds only pure logic: the same rule
# the layer check (build-logic's LayersPlugin) uses to let a plugin's rules depend on it.
ANDROID_PLUGIN = re.compile(r"libs\.plugins\.android\.")
COMPLEXITY = re.compile(r"\(complexity: (\d+)\)")


@dataclasses.dataclass(frozen=True)
class Parts:
    """What is measured: the modules, those Pitest mutates, and each test task's results."""

    modules: tuple[str, ...]
    mutated: tuple[str, ...]
    results: tuple[tuple[str, str], ...]

    @property
    def test_tasks(self) -> tuple[str, ...]:
        """The Gradle task behind each of `results`: `plugins/sms/rules` runs `:plugins:sms:rules:test`."""
        return tuple(":" + module.replace("/", ":") + ":" + task for module, task in self.results)


def pure_capabilities(root: Path) -> list[str]:
    """The capabilities that hold only pure logic: their build file applies no Android plugin."""
    shelf = root / "capabilities"
    builds = sorted(shelf.glob("*/build.gradle.kts")) if shelf.is_dir() else []
    return [f"capabilities/{b.parent.name}" for b in builds if not ANDROID_PLUGIN.search(b.read_text())]


def parts(root: Path) -> Parts:
    """The parts, found by walking `plugins/` and `capabilities/`, so a new module is never left out.

    A plugin is a folder there with a build file, and an Android library. Its rules module,
    `plugins/<name>/rules`, is plain Kotlin, so Pitest mutates it as it does the core. A
    capability, `capabilities/<name>`, is an Android library too, so it is tested and measured
    but not mutated, unless it holds only pure logic (ADR-CVM-007): its build file applies no
    Android plugin, so it is tested off the phone and mutated like a rules module.
    """
    folder = root / "plugins"
    plugins = sorted(
        f"plugins/{d.name}" for d in folder.iterdir() if d.is_dir() and (d / "build.gradle.kts").is_file()
    )
    rules = [f"{p}/rules" for p in plugins if (root / p / "rules" / "build.gradle.kts").is_file()]
    shelf = root / "capabilities"
    capabilities = sorted(
        f"capabilities/{d.name}"
        for d in (shelf.iterdir() if shelf.is_dir() else ())
        if d.is_dir() and (d / "build.gradle.kts").is_file()
    )
    pure = pure_capabilities(root)
    return Parts(
        modules=("core", "plugin-api", "app", *plugins, *rules, *capabilities),
        mutated=("core", "plugin-api", *rules, *pure),  # Pitest cannot run Android unit tests
        results=(
            ("core", "test"),
            ("plugin-api", "test"),
            ("app", "testDebugUnitTest"),
            *((p, "testDebugUnitTest") for p in plugins),
            *((r, "test") for r in rules),
            *((c, "test" if c in pure else "testDebugUnitTest") for c in capabilities),
        ),
    )


def _parse(path: Path) -> ET.Element:
    return ET.parse(path).getroot()  # noqa: S314 - our own build's reports


def coverage(report: Path) -> float:
    """The share of lines run by the tests, in percent, from Kover's merged XML report."""
    line = next(c for c in _parse(report).findall("counter") if c.get("type") == "LINE")
    missed, covered = int(line.get("missed", "0")), int(line.get("covered", "0"))
    return round(100 * covered / (missed + covered), 2) if missed + covered else 0.0


def mutants(reports: list[Path], may_be_missing: set[Path]) -> dict[str, int]:
    """Mutants the tests caught, of all made, over Pitest's XML reports.

    Only a report in `may_be_missing` may be absent: a module in NO_MUTANTS, whose classes are
    all data-only, so Pitest makes no mutants and writes no report. Any other gap stops the
    measure rather than counting less.
    """
    absent = [r for r in reports if not r.exists() and r not in may_be_missing]
    if absent:
        sys.exit(f"no Pitest report at {', '.join(map(str, absent))}; only a green tree is measured.")
    made = [m for r in reports if r.exists() for m in _parse(r).findall("mutation")]
    return {"killed": sum(m.get("detected") == "true" for m in made), "total": len(made)}


def _undetected(status: str | None) -> str | None:
    return {"SURVIVED": "survived", "NO_COVERAGE": "no_coverage"}.get(status or "")


def _present(reports: dict[str, Path], may_be_missing: set[Path]) -> dict[str, Path]:
    absent = [r for r in reports.values() if not r.exists() and r not in may_be_missing]
    if absent:
        sys.exit(f"no Pitest report at {', '.join(map(str, absent))}; only a green tree is measured.")
    return {module: r for module, r in reports.items() if r.exists()}


def mutants_by_module(reports: dict[str, Path], may_be_missing: set[Path]) -> dict[str, dict[str, int]]:
    """Each module's mutants: caught, survived, not reached by any test, and all made.

    Kept per module so a new module, or one that gains much, cannot hide a drop in another.
    The same reports as `mutants`, and the same rule for one that is missing.
    """
    found = {}
    for module, report in _present(reports, may_be_missing).items():
        made = _parse(report).findall("mutation")
        missed = [_undetected(m.get("status")) for m in made if m.get("detected") != "true"]
        found[module] = {
            "killed": len(made) - len(missed),
            "survived": missed.count("survived"),
            "no_coverage": missed.count("no_coverage"),
            "total": len(made),
        }
    return found


def survivors(reports: dict[str, Path], may_be_missing: set[Path]) -> dict[str, int]:
    """Mutants no test caught, per source file, by its package path: `core/org/x/Pairing.kt`.

    The package comes from the mutated class, so two files of one name in different packages
    keep their own counts.
    """
    found: dict[str, int] = {}
    for module, report in _present(reports, may_be_missing).items():
        for m in _parse(report).findall("mutation"):
            if m.get("detected") != "true":
                package = (m.findtext("mutatedClass") or "").rpartition(".")[0].replace(".", "/")
                file = f"{module}/{package}/{m.findtext('sourceFile')}"
                found[file] = found.get(file, 0) + 1
    return found


def passed_tests(folders: list[Path]) -> int:
    """Tests that passed, over every JUnit result file under `folders`."""
    total = 0
    for folder in folders:
        for path in folder.rglob("TEST-*.xml"):
            suite = _parse(path)
            total += int(suite.get("tests", "0")) - sum(
                int(suite.get(k, "0")) for k in ("failures", "errors", "skipped")
            )
    return total


def _short(path: str, root: Path) -> str:
    """`core/src/main/kotlin/org/x/Tailnet.kt` as `core/Tailnet.kt`."""
    rel = Path(path).relative_to(root).as_posix()
    module = rel.split("/src/")[0]
    return f"{module}/{Path(path).name}"


def complexity(report: Path, root: Path) -> dict[str, int]:
    """The most tangled function in each file, by detekt's cyclomatic count."""
    out: dict[str, int] = {}
    for file in _parse(report).findall("file"):
        scores = [
            int(m[1])
            for e in file.findall("error")
            if e.get("source") == COMPLEXITY_RULE and (m := COMPLEXITY.search(e.get("message", "")))
        ]
        if scores:
            out[_short(file.get("name", ""), root)] = max(scores)
    return out


def detekt_findings(report: Path) -> int:
    """Findings from detekt, leaving out the complexity rule, which is set to report every function."""
    return sum(e.get("source") != COMPLEXITY_RULE for e in _parse(report).iter("error"))


def android_lint_errors(reports: list[Path]) -> int:
    """Android lint's errors and fatal issues; warnings are left out."""
    return sum(
        i.get("severity") in {"Error", "Fatal"}
        for r in reports
        if r.exists()
        for i in _parse(r).iter("issue")
    )


def compiler_warnings(output: str) -> int:
    """The warnings Kotlin's compiler printed, one `w:` line each."""
    return sum(line.startswith("w: ") for line in output.splitlines())


def _sources(folders: list[Path]) -> list[Path]:
    return sorted(p for f in folders for p in f.rglob("*.kt"))


def _meaningful(path: Path) -> list[str]:
    """The file's lines with indentation collapsed, leaving out blank lines and NOISE."""
    lines = (" ".join(line.split()) for line in path.read_text(encoding="utf-8").splitlines())
    return [line for line in lines if line and not NOISE.search(line)]


def duplication(folders: list[Path]) -> float:
    """The share of lines, in percent, in a repeated block.

    A block is BLOCK or more lines in a row appearing more than once, within a file or across
    files, ignoring indentation: claude-voice's measure, except that lines saying nothing on
    their own (NOISE) are left out first.
    """
    files = {p: _meaningful(p) for p in _sources(folders)}
    where: dict[tuple[str, ...], list[tuple[Path, int]]] = {}
    for path, lines in files.items():
        for i in range(len(lines) - BLOCK + 1):
            where.setdefault(tuple(lines[i : i + BLOCK]), []).append((path, i))
    copied = {
        (p, j) for spots in where.values() if len(spots) > 1 for p, i in spots for j in range(i, i + BLOCK)
    }
    total = sum(len(lines) for lines in files.values())
    return round(100 * len(copied) / total, 2) if total else 0.0


def _package_graph(folders: list[Path], prefix: str) -> dict[str, set[str]]:
    graph: dict[str, set[str]] = {}
    for path in _sources(folders):
        text = path.read_text(encoding="utf-8")
        own = re.search(r"^package\s+([\w.]+)", text, re.MULTILINE)
        if not own:
            continue
        used = {
            ".".join(name.split(".")[:-1])
            for name in re.findall(r"^import\s+([\w.]+)", text, re.MULTILINE)
            if name.startswith(prefix + ".")
        }
        graph.setdefault(own[1], set()).update(used - {own[1]})
    for targets in list(graph.values()):
        for target in targets:
            graph.setdefault(target, set())
    return graph


def cycles(folders: list[Path], prefix: str = PREFIX) -> int:
    """How many groups of packages import each other in a circle (Tarjan's components)."""
    graph = _package_graph(folders, prefix)
    index: dict[str, int] = {}
    low: dict[str, int] = {}
    stack: list[str] = []
    groups = 0

    def visit(node: str) -> None:
        nonlocal groups
        index[node] = low[node] = len(index)
        stack.append(node)
        for nxt in graph[node]:
            if nxt not in index:
                visit(nxt)
                low[node] = min(low[node], low[nxt])
            elif nxt in stack:
                low[node] = min(low[node], index[nxt])
        if low[node] == index[node]:
            size = len(stack) - stack.index(node)
            del stack[-size:]
            groups += size > 1

    for name in sorted(graph):
        if name not in index:
            visit(name)
    return groups


def layer_violations(output: str, *, ok: bool) -> int:
    """The module edges checkLayers refused: each is listed on its own indented line."""
    if ok:
        return 0
    after = output.split("are broken:", 1)[-1]
    return sum(1 for line in after.splitlines() if line.startswith("  ") and line.strip())


def gradle(*args: str) -> subprocess.CompletedProcess[str]:
    """Runs Gradle on the tree with every plugin picked, so each one and its rules are measured."""
    return subprocess.run(  # noqa: S603 - fixed arguments
        [str(ROOT / "gradlew"), "--console=plain", ALL_PLUGINS, *args],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )


def _must(run: subprocess.CompletedProcess[str], what: str) -> subprocess.CompletedProcess[str]:
    if run.returncode:
        sys.exit(f"{what} failed; only a green tree is measured.\n{run.stdout[-3000:]}{run.stderr[-3000:]}")
    return run


KEYS = (
    "coverage",
    "mutants",
    "tests",
    "lint_errors",
    "type_errors",
    "cycles",
    "layer_violations",
    "duplication",
    "complexity",
    "test_seconds",
    "test_budget",
    "mutants_by_module",
    "survivors",
)


def pitest(module: str) -> Path:
    """Where Pitest writes a module's report."""
    return ROOT / module / "build" / "reports" / "pitest" / "mutations.xml"


# Robolectric starts an Android image before its first test; on CI that put the timed run at
# 51.5 s when the time still had a budget (#169), so the timed run leaves its tests out.
# Nothing caps any test run's time: the owner's rule.
LEAVE_OUT_ROBOLECTRIC = "-PcvLeaveOutRobolectric"


def timed_tests(found: Parts) -> tuple[str, ...]:
    """What the timed test run passes Gradle: every test task, run again, without Robolectric's."""
    return (LEAVE_OUT_ROBOLECTRIC, *(a for task in found.test_tasks for a in (task, "--rerun")))


def measure() -> dict[str, object]:
    """Every measure, from the tree as it is."""
    found = parts(ROOT)
    compiled = _must(gradle("--rerun-tasks", "compileTestKotlin", "compileDebugUnitTestKotlin"), "Compiling")
    started = time.monotonic()
    _must(gradle(*timed_tests(found)), "The tests")
    seconds = round(time.monotonic() - started, 1)
    reports = (
        "koverXmlReport",
        "detektMeasure",
        *(":" + m.replace("/", ":") + ":pitest" for m in found.mutated),
        "lintDebug",
    )
    _must(gradle(*reports), "Measuring")
    layers = gradle("checkLayers")
    sources = [ROOT / m / "src" / "main" for m in found.modules]
    detekt = ROOT / "build" / "reports" / "detekt" / "measure.xml"
    lint = [ROOT / m / "build" / "reports" / "lint-results-debug.xml" for m in found.modules]
    pitests = {m: pitest(m) for m in found.mutated}
    missing = {pitest(m) for m in NO_MUTANTS}
    levels = {
        "coverage": coverage(ROOT / "build" / "reports" / "kover" / "report.xml"),
        "mutants": mutants([pitest(m) for m in found.mutated], {pitest(m) for m in NO_MUTANTS}),
        "tests": passed_tests([ROOT / m / "build" / "test-results" / t for m, t in found.results]),
        "lint_errors": detekt_findings(detekt) + android_lint_errors(lint),
        "type_errors": compiler_warnings(compiled.stdout + compiled.stderr),
        "cycles": cycles(sources),
        "layer_violations": layer_violations(layers.stdout + layers.stderr, ok=layers.returncode == 0),
        "duplication": duplication(sources),
        "complexity": complexity(detekt, ROOT),
        "test_seconds": seconds,
        "test_budget": None,
        "mutants_by_module": mutants_by_module(pitests, missing),
        "survivors": survivors(pitests, missing),
    }
    assert tuple(levels) == KEYS  # noqa: S101 - the keys the bridge is told about
    return levels


def main() -> None:
    """Measure, and write the levels where `--out` says."""
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    levels = measure()
    args.out.write_text(json.dumps(levels, indent=2, sort_keys=True) + "\n")
    print(json.dumps(levels, indent=2, sort_keys=True))  # noqa: T201 - the run's log


if __name__ == "__main__":
    main()
