"""What the ratchet refuses and lets through, for the app's code-health levels."""

import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).parent.parent / "scripts"))

import ratchet


def levels(**changes):
    base = {
        "coverage": 60.0,
        "mutants": {"killed": 42, "total": 45},
        "tests": 32,
        "lint_errors": 22,
        "type_errors": 0,
        "cycles": 0,
        "layer_violations": 0,
        "duplication": 0.0,
        "complexity": {"core/Tailnet.kt": 6},
        "test_seconds": 5.0,
        "test_budget": None,
    }
    return {**base, **changes}


def test_levels_as_good_as_the_base_pass():
    assert ratchet.compare(levels(), levels(), set()) == []


def test_a_measure_that_gets_worse_fails_the_check():
    found = ratchet.compare(levels(), levels(tests=31, lint_errors=23), set())
    assert found == ["tests got worse: 32 -> 31", "lint_errors got worse: 22 -> 23"]


def test_fewer_mutants_caught_is_worse_even_with_more_made():
    assert ratchet.compare(levels(), levels(mutants={"killed": 42, "total": 50}), set())


def test_coverage_may_wobble_half_a_point():
    assert ratchet.compare(levels(), levels(coverage=59.6), set()) == []
    assert ratchet.compare(levels(), levels(coverage=59.4), set())


def test_an_exception_line_lets_that_measure_get_worse():
    allowed = ratchet.exceptions("Some text.\nRatchet-Exception: tests - the old tests were wrong\n")
    assert allowed == {"tests"}
    assert ratchet.compare(levels(), levels(tests=30), allowed) == []


def test_an_exception_counts_only_with_a_reason_after_a_dash():
    text = (
        "Ratchet-Exception: tests\n"
        "Ratchet-Exception: coverage -\n"
        "Ratchet-Exception: lint_errors because reasons\n"
        "Ratchet-Exception: mutants - the new module starts low\n"
    )
    assert ratchet.exceptions(text) == {"mutants"}


def test_a_file_whose_worst_function_gets_worse_fails():
    found = ratchet.compare(levels(), levels(complexity={"core/Tailnet.kt": 7}), set())
    assert found == ["complexity of core/Tailnet.kt got worse: 6 -> 7"]


def test_a_new_file_may_not_start_above_the_ceiling():
    now = levels(complexity={"core/Tailnet.kt": 6, "core/New.kt": ratchet.NEW_FILE_CEILING + 1})
    assert len(ratchet.compare(levels(), now, set())) == 1
    now = levels(complexity={"core/Tailnet.kt": 6, "core/New.kt": ratchet.NEW_FILE_CEILING})
    assert ratchet.compare(levels(), now, set()) == []


def test_the_tests_time_never_fails_a_change():
    # The owner's rule: no time caps on test runs, removed rather than raised (ADR-CV-021, #227).
    assert ratchet.compare(levels(), levels(test_seconds=10_000.0), set()) == []


def test_no_time_budget_is_kept_anywhere():
    root = pathlib.Path(__file__).parent.parent
    assert not (root / "quality.json").exists()
    assert not hasattr(ratchet, "budget")
    assert not hasattr(ratchet, "DEFAULT_BUDGET")
    assert "budget" not in str(ratchet.compare.__annotations__)


def test_a_measure_the_base_did_not_have_is_not_compared():
    base = levels()
    del base["mutants"]
    assert ratchet.compare(base, levels(mutants={"killed": 0, "total": 9}), set()) == []


BASELINE = """<?xml version="1.0" ?>
<SmellBaseline>
  <ManuallySuppressedIssues/>
  <CurrentIssues>
{}
  </CurrentIssues>
</SmellBaseline>
"""


def _baseline(*ids):
    return BASELINE.format("\n".join(f"    <ID>{i}</ID>" for i in ids))


def test_the_detekt_baseline_may_only_shrink():
    base = _baseline("MagicNumber:A.kt$1", "MaxLineLength:B.kt$x")
    assert ratchet.baseline_added(base, _baseline("MagicNumber:A.kt$1")) == []
    assert ratchet.baseline_added(base, _baseline("MagicNumber:A.kt$1", "ReturnCount:C.kt$f")) == [
        "ReturnCount:C.kt$f"
    ]


def test_with_no_baseline_on_the_base_every_entry_is_new():
    assert ratchet.baseline_added(None, _baseline("MagicNumber:A.kt$1")) == ["MagicNumber:A.kt$1"]


def test_main_kept_levels_are_used_when_there_are_some(tmp_path):
    kept = tmp_path / "levels.json"
    kept.write_text('{"coverage": 1.0}')
    assert ratchet.base_levels(kept, lambda: {"coverage": 2.0}) == {"coverage": 1.0}


def test_when_main_kept_no_levels_the_base_is_measured(tmp_path):
    assert ratchet.base_levels(tmp_path / "missing.json", lambda: {"coverage": 2.0}) == {"coverage": 2.0}
    assert ratchet.base_levels(None, lambda: {"coverage": 2.0}) == {"coverage": 2.0}


def by_module(**scores):
    return {
        m.replace("_", "-"): {"killed": k, "survived": t - k, "no_coverage": 0, "total": t}
        for m, (k, t) in scores.items()
    }


def test_a_drop_in_one_module_fails_even_when_the_total_holds():
    base = levels(mutants_by_module=by_module(core=(90, 100), plugin_api=(10, 20)))
    # The total rises from 100/120 to 109/130, but core falls from 90% to 89%.
    now = levels(mutants_by_module=by_module(core=(89, 100), plugin_api=(20, 30)))
    assert ratchet.compare(base, now, set()) == ["mutants of core got worse: 90.0% -> 89.0%"]


def test_a_drop_in_one_module_passes_with_the_mutants_exception():
    base = levels(mutants_by_module=by_module(core=(90, 100)))
    now = levels(mutants_by_module=by_module(core=(89, 100)))
    assert ratchet.compare(base, now, {"mutants"}) == []


def test_a_new_module_starts_its_own_baseline():
    base = levels(mutants_by_module=by_module(core=(90, 100)))
    now = levels(mutants_by_module=by_module(core=(90, 100), plugin_api=(1, 10)))
    assert ratchet.compare(base, now, set()) == []


def test_a_new_survivor_in_a_file_the_change_touched_fails():
    base = levels(survivors={"core/Pairing.kt": 1})
    now = levels(survivors={"core/Pairing.kt": 2, "core/Gate.kt": 1})
    found = ratchet.compare(base, now, set(), changed={"core/Pairing.kt"})
    assert found == ["a mutant survives in core/Pairing.kt, which this change touched: 1 -> 2"]


def test_a_survivor_in_an_untouched_file_or_with_the_exception_passes():
    base = levels(survivors={})
    now = levels(survivors={"core/Gate.kt": 1})
    assert ratchet.compare(base, now, set(), changed={"core/Pairing.kt"}) == []
    assert ratchet.compare(base, now, {"mutants"}, changed={"core/Gate.kt"}) == []


def test_changed_sources_are_named_by_package_path_as_survivors_are():
    paths = [
        "core/src/main/kotlin/org/claudevoice/mobile/core/Pairing.kt",
        "plugins/status/src/main/kotlin/org/x/StatusPlugin.kt",
        "plugin-api/src/main/java/org/y/Old.kt",
        "core/src/test/kotlin/org/claudevoice/mobile/core/PairingTest.kt",
        "scripts/ratchet.py",
    ]
    assert ratchet.changed_sources(paths) == {
        "core/org/claudevoice/mobile/core/Pairing.kt",
        "plugins/status/org/x/StatusPlugin.kt",
        "plugin-api/org/y/Old.kt",
    }


def test_a_module_that_is_no_longer_measured_fails_unless_excepted():
    base = levels(mutants_by_module=by_module(core=(90, 100), plugin_api=(10, 20)))
    now = levels(mutants_by_module=by_module(core=(90, 100)))
    assert ratchet.compare(base, now, set()) == ["mutants of plugin-api are no longer measured"]
    assert ratchet.compare(base, now, {"mutants"}) == []
