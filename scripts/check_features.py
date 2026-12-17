"""Checks feature-list.json, and compares its claims with the reports of the last test run.

Usage: check_features.py FEATURE_LIST [--baseline FILE] [--reports DIRECTORY ...]

Always:          ids, dependencies and the form of every acceptance step.
With --baseline: no feature and no acceptance step of that older version has disappeared.
With --reports:  every step of a feature that claims "passes": true names its proof. A proof is
                 "LedgerPostingIT#method_name", which must have run and passed, or "manual: date, what
                 was done". No test was skipped.
"""

import argparse
import json
import pathlib
import re
import sys
import xml.etree.ElementTree as ElementTree

MANUAL = re.compile(r"manual: \d{4}-\d{2}-\d{2}, .{20,}")
TEST = re.compile(r"\w+#\w+")


def load(path):
    return json.loads(pathlib.Path(path).read_text())["features"]


def structure_problems(features):
    ids = [feature["id"] for feature in features]
    by_id = {feature["id"]: feature for feature in features}
    for duplicate in sorted({i for i in ids if ids.count(i) > 1}):
        yield f"{duplicate}: id is used more than once"
    for feature in features:
        if not isinstance(feature["passes"], bool):
            yield f"{feature['id']}: passes must be true or false"
        if not feature["acceptance"]:
            yield f"{feature['id']}: has no acceptance steps"
        for step in feature["acceptance"]:
            for proof in step["proof"]:
                if not MANUAL.fullmatch(proof) and not TEST.fullmatch(proof):
                    yield f"{feature['id']}: not a proof: {proof}"
        for dependency in feature["dependencies"]:
            if dependency not in by_id:
                yield f"{feature['id']}: depends on unknown {dependency}"
            elif feature["passes"] and not by_id[dependency]["passes"]:
                yield f"{feature['id']}: passes, but its dependency {dependency} does not"


def text_of(step):
    return step if isinstance(step, str) else step["step"]


def removed_requirements(features, baseline):
    current = {feature["id"]: {text_of(step) for step in feature["acceptance"]} for feature in features}
    for feature in baseline:
        if feature["id"] not in current:
            yield f"{feature['id']}: was removed"
            continue
        for step in feature["acceptance"]:
            if text_of(step) not in current[feature["id"]]:
                yield f"{feature['id']}: this step was removed or changed: {text_of(step)}"


def read_results(directories):
    """Maps "Class#method" to True if all its runs passed. Parameterized tests run several times."""
    results, skipped = {}, []
    for directory in directories:
        for report in pathlib.Path(directory).glob("TEST-*.xml"):
            for case in ElementTree.parse(report).getroot().iter("testcase"):
                # Parameterized tests are reported as "name(String)[1]".
                method = re.split(r"[(\[{]", case.get("name"), maxsplit=1)[0]
                name = f"{case.get('classname').rsplit('.', 1)[-1]}#{method}"
                if case.find("skipped") is not None:
                    skipped.append(name)
                passed = not any(case.find(tag) is not None for tag in ("failure", "error", "skipped"))
                results[name] = results.get(name, True) and passed
    return results, skipped


def claim_problems(features, results, skipped):
    for name in skipped:
        yield f"{name} was skipped"
    for feature in features:
        if not feature["passes"]:
            continue
        for step in feature["acceptance"]:
            if not step["proof"]:
                yield f"{feature['id']}: passes, but nothing proves: {step['step']}"
            for proof in step["proof"]:
                if TEST.fullmatch(proof) and proof not in results:
                    yield f"{feature['id']}: {proof} did not run"
                elif TEST.fullmatch(proof) and not results[proof]:
                    yield f"{feature['id']}: {proof} failed or was skipped"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("features")
    parser.add_argument("--baseline")
    parser.add_argument("--reports", nargs="+")
    arguments = parser.parse_args()

    features = load(arguments.features)
    problems = list(structure_problems(features))
    if arguments.baseline:
        problems += removed_requirements(features, load(arguments.baseline))
    if arguments.reports:
        problems += claim_problems(features, *read_results(arguments.reports))
    for problem in problems:
        print(f"feature-list: {problem}", file=sys.stderr)
    if problems:
        sys.exit(1)

    passing = [feature for feature in features if feature["passes"]]
    steps = [step for feature in passing for step in feature["acceptance"]]
    by_hand = [step for step in steps if not any(TEST.fullmatch(proof) for proof in step["proof"])]
    print(f"{len(passing)} of {len(features)} features pass")
    print(f"{len(steps)} acceptance steps: {len(steps) - len(by_hand)} proven by tests, {len(by_hand)} checked by hand")


if __name__ == "__main__":
    main()
