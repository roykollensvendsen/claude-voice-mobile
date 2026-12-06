"""No job that runs tests or mutation has a time cap (the owner's rule, ADR-CV-021, #227).

A job is read from its own line under `jobs:` to the next job's line. One that runs Gradle or
pytest runs tests, and so carries no `timeout-minutes`. A job that runs neither may keep one.
"""

import pathlib
import re

import pytest

ROOT = pathlib.Path(__file__).parent.parent
WORKFLOWS = sorted((ROOT / ".github" / "workflows").glob("*.yml"))
RUNS_TESTS = re.compile(r"gradlew|pytest")


def jobs(workflow: str) -> dict[str, str]:
    """Each job's name and its lines, from a workflow's `jobs:` block."""
    _, found, block = workflow.partition("\njobs:\n")
    if not found:
        missing = "the workflow has no jobs: block to read"
        raise ValueError(missing)
    parts = re.split(r"^  ([A-Za-z0-9_-]+):\n", block, flags=re.MULTILINE)
    return dict(zip(parts[1::2], parts[2::2], strict=True))


def capped_test_jobs(workflow: str) -> list[str]:
    """The jobs in a workflow that run tests and still carry a time cap."""
    return [n for n, body in jobs(workflow).items() if RUNS_TESTS.search(body) and "timeout-minutes" in body]


def test_the_reading_finds_a_capped_test_job_and_lets_others_be():
    workflow = (
        "name: x\non: push\njobs:\n"
        "  lint:\n    timeout-minutes: 5\n    steps:\n      - run: committed\n"
        "  tests:\n    timeout-minutes: 20\n    steps:\n      - run: ./gradlew check\n"
        "  py:\n    steps:\n      - run: uv run pytest\n"
    )
    assert capped_test_jobs(workflow) == ["tests"]


def test_no_job_that_runs_tests_has_a_time_cap():
    found = [f"{w.name}: {job}" for w in WORKFLOWS for job in capped_test_jobs(w.read_text())]
    assert found == []


def test_a_workflow_without_jobs_is_named_as_such():
    with pytest.raises(ValueError, match="no jobs: block"):
        jobs("name: x\non: push\n")
