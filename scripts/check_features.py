"""Checks feature-list.json, and compares its claims with the reports of the last test run.

Usage: check_features.py FEATURE_LIST [REPORT_DIRECTORY ...]

Without report directories only the structure is checked. With them, every feature that claims
"passes": true must list tests, and each of those must have run and passed.
A test is named "LedgerPostingIT" (the whole class) or "LedgerPostingIT#method_name".
"""

import json
import pathlib
import re
import sys
import xml.etree.ElementTree as ElementTree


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
        for dependency in feature["dependencies"]:
            if dependency not in by_id:
                yield f"{feature['id']}: depends on unknown {dependency}"
            elif feature["passes"] and not by_id[dependency]["passes"]:
                yield f"{feature['id']}: passes, but its dependency {dependency} does not"


def read_results(directories):
    """Maps a test class, and each of its methods, to True if everything in it passed."""
    results = {}
    for directory in directories:
        for report in pathlib.Path(directory).glob("TEST-*.xml"):
            for case in ElementTree.parse(report).getroot().iter("testcase"):
                test_class = case.get("classname").rsplit(".", 1)[-1]
                # Parameterized tests are reported as "name(String)[1]".
                method = re.split(r"[(\[{]", case.get("name"), maxsplit=1)[0]
                passed = not any(case.find(tag) is not None for tag in ("failure", "error", "skipped"))
                for name in (test_class, f"{test_class}#{method}"):
                    results[name] = results.get(name, True) and passed
    return results


def claim_problems(features, results):
    for feature in features:
        if not feature["passes"]:
            continue
        if not feature["tests"]:
            yield f"{feature['id']}: passes, but lists no tests"
        for test in feature["tests"]:
            if test not in results:
                yield f"{feature['id']}: {test} did not run"
            elif not results[test]:
                yield f"{feature['id']}: {test} failed or was skipped"


def main():
    features = json.loads(pathlib.Path(sys.argv[1]).read_text())["features"]
    problems = list(structure_problems(features))
    if len(sys.argv) > 2:
        problems += claim_problems(features, read_results(sys.argv[2:]))
    for problem in problems:
        print(f"feature-list: {problem}", file=sys.stderr)
    if problems:
        sys.exit(1)
    print(f"{sum(feature['passes'] for feature in features)} of {len(features)} features pass")


if __name__ == "__main__":
    main()
