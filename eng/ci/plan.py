"""Select Maven product checks between two committed Git trees."""

import argparse
import json
import os
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path

from products import GROUP, documentation, git, maven_modules, paths, reactor_settings, registry, tree
import registry as checks_registry


def dependents(roots, products):
    affected = set(roots)
    while affected:
        additions = {
            name for name, product in products.items()
            if product.dependencies & affected or "*" in product.dependencies
        } - affected
        if not additions:
            break
        affected.update(additions)
    return affected


def affected_modules(base, head, modules, settings, products):
    previous = maven_modules(base)
    known = modules.keys() | previous.keys()
    selected = set()
    shipped = set()
    for path in paths("diff", "--no-ext-diff", "--no-renames", "--name-only", "-z", base, head):
        parts = path.split("/", 2)
        if len(parts) == 3 and parts[0] == "modules" and parts[1] in known:
            name, relative = parts[1:]
            if documentation(relative):
                continue
            selected.add(name)
            if not relative.startswith("src/test/"):
                shipped.add(name)
        elif path == "LICENSE":  # Every product includes the repository license in its JAR.
            shipped.update(modules)
        elif path == "products.json":
            old = registry(base, previous) if git("ls-tree", base, "--", "products.json") else {}
            for product, spec in products.items():
                if spec != old.get(product):
                    selected.update(spec["packages"])
        elif path == "pom.xml" and settings == reactor_settings(base, previous):
            continue  # Product additions and removals are already routed through their own POMs.
        elif not documentation(path):
            selected.update(modules)

    selected.update(dependents(shipped, previous))
    selected.update(dependents(shipped, modules))
    return selected & modules.keys()


def plan(base, head, *, full=False):
    head = tree(head)
    modules = maven_modules(head)
    settings = reactor_settings(head, modules)
    products = registry(head, modules)
    selected = set(modules) if full else affected_modules(tree(base), head, modules, settings, products)
    return {
        "modules": sorted(selected),
        "versions": {name: modules[name].version for name in sorted(selected)},
        "products": sorted(product for product, spec in products.items() if selected.intersection(spec["packages"])),
        "smoke": {name: output for spec in products.values() for name, output in spec["smoke"].items() if name in selected},
    }



def commit(ref):
    return git("rev-parse", "--verify", "--end-of-options", ref + "^{commit}").decode().strip()


def registry_identity(revision):
    entry = git("ls-tree", revision, "--", "eng/ci/registry.py")
    return {"commit": revision, "registry_blob": entry.split()[2].decode() if entry else None,
            "source": "committed registry" if entry else "reviewed control registry for historical pre-migration tree"}


def plan_checks(base, head="HEAD", *, full=False, event="push", target="mxc", checkout=None):
    merge_event = event in {"pull_request", "merge_group"}
    if merge_event and target not in checks_registry.INTEGRATION_BRANCHES:
        raise ValueError("MXC integration pull requests must target mxc or main")
    head = commit(head)
    if checkout is not None and commit(checkout) != head:
        raise ValueError("The checked-out commit differs from the event head")
    if base and not set(base) <= {"0"}:
        try:
            base = commit(base)
        except subprocess.CalledProcessError as exc:
            raise ValueError("The event base is unavailable; fetch complete history before planning") from exc
    else:
        base = None
        full = True
    if merge_event:
        if base is None:
            raise ValueError("Pull request and merge queue events require the actual base commit")
        common = git("merge-base", base, head).decode().strip()
        if common != base and (event == "merge_group" or target == "main"):
            raise ValueError("The checked head must contain the actual base commit for a promotion or merge queue")
        base = common
    head_files = checks_registry.files_at(head)
    previous_files = checks_registry.files_at(base)
    if base:
        # The verification checkout omits nested attributes, including the
        # whitespace rules for byte-preserved third-party licenses.
        git("--attr-source=" + head, "diff", "--check", base, head)
        changed = paths("diff", "--no-ext-diff", "--no-renames", "--name-only", "-z", base, head)
    else:
        changed = sorted(head_files)
    current, current_rules, machines = checks_registry.read_registry(head)
    previous, previous_rules, _ = checks_registry.read_registry(base) if base else (current, current_rules, machines)
    if full:
        selected = set(current)
    else:
        new = checks_registry.affected_checks(changed, current, current_rules)
        old = checks_registry.affected_checks(changed, previous, previous_rules)
        selected = (new | old) & current.keys()
    bootstrap_base = base
    bootstrap_paths = changed
    if base is None:
        # A first push to main uses main history. Feature branches use the
        # prior MXC integration history for staging.
        integration = "main" if target == "main" else "mxc"
        reference = "refs/remotes/origin/" + integration
        if subprocess.run(["git", "show-ref", "--verify", "--quiet", reference]).returncode != 0:
            raise ValueError(f"First-push/full planning requires fetched origin/{integration}; fetch the authorized target history")
        try:
            bootstrap_base = git("merge-base", reference, head).decode().strip()
        except subprocess.CalledProcessError as exc:
            raise ValueError(f"Cannot establish origin/{integration} ancestry; fetch complete target and head history") from exc
        previous_files = checks_registry.files_at(bootstrap_base)
        bootstrap_paths = paths("diff", "--no-ext-diff", "--no-renames", "--name-only", "-z", bootstrap_base, head)
        previous, previous_rules, _ = checks_registry.read_registry(bootstrap_base)
    bootstrap = checks_registry.bootstrap_change(bootstrap_paths, previous_files, head_files)
    # A first-push inventory includes unrelated repository scaffolding. Use its
    # exact target-relative changed inputs for stage readiness, while retaining the
    # complete first-push impact population above.
    stage_changed = bootstrap_paths if base is None else changed
    rules = previous_rules + current_rules
    stage_roots = (checks_registry.classify(stage_changed, current, current_rules)
                   | checks_registry.classify(stage_changed, previous, previous_rules))
    control_checks = {}
    if selected.intersection(checks_registry.POST_INTEGRATION_CHECKS) and any(
            checks_registry.matches(path, pattern) and set(owners).intersection(checks_registry.POST_INTEGRATION_CHECKS)
            for path in stage_changed for pattern, owners in rules):
        selected.add("mxc-ci")
        control_checks["mxc-ci"] = "regress changed review/release controls without asserting formal product acceptance"
    deferred, stage_evidence = checks_registry.integration_deferred(selected, stage_roots, stage_changed,
                  previous_files, head_files, previous, current, previous_rules, current_rules)
    stage_base = bootstrap_base if base is None else base
    stage_comparison = {"before": registry_identity(stage_base), "head": registry_identity(head)}
    impact_reasons = {}
    direct_owners = {path: checks_registry.path_owners(path, rules) for path in changed}
    unknown_inputs = sorted(path for path, owners in direct_owners.items() if not owners and not documentation(path))
    for name in sorted(selected):
        direct = sorted(path for path, owners in direct_owners.items() if name in owners)
        dependencies = set(previous.get(name, {}).get("dependencies", [])) | set(current[name]["dependencies"])
        impact_reasons[name] = {"changed_inputs": direct, "affected_dependencies": sorted(dependencies & selected)}
        if unknown_inputs:
            impact_reasons[name]["unregistered_inputs"] = unknown_inputs
        if name in control_checks:
            impact_reasons[name]["control_regression"] = control_checks[name]
    active = selected - deferred.keys()
    lanes = checks_registry.lanes_for(active, current, machines)
    release_rehearsal = (
        (merge_event or (event == "push" and target in checks_registry.INTEGRATION_BRANCHES))
        and (any(checks_registry.release_control(path) for path in stage_changed)
             or (bool({"mxc-packaging", "mxc-jvm-tests"} & active)
                 and any(not documentation(path) for path in stage_changed)))
    )
    metadata_only = (checks_registry.reviewed_java_metadata(stage_base, previous_files)
                     and checks_registry.reviewed_java_metadata(head, head_files))
    retirements = [checks_registry.RETIRED_JAVA_CONFIGURATION] if selected and metadata_only else []
    # Whole-language removal remains an analyzed source change. The exact
    # two-tree metadata exception above is the sole narrow retirement proof.
    languages = checks_registry.languages_for(previous_files | head_files, selected, metadata_only=metadata_only)
    result = plan(base, head, full=full)
    result.update({"schema_version": 1, "event": event, "target": target, "base": base, "head": head,
                   "changed_paths": sorted(changed), "bootstrap_base": bootstrap_base, "affected_checks": sorted(selected),
                   "deferred": deferred, "stage_comparison": stage_comparison, "stage_evidence": stage_evidence,
                   "impact_reasons": impact_reasons, "control_checks": control_checks, "lanes": lanes,
                   "product_jobs": checks_registry.product_jobs(lanes), "codeql_languages": languages,
                   "release_rehearsal": release_rehearsal,
                   "codeql_retirements": retirements,
                   "machine_requirements": {lane["machine"]: machines[lane["machine"]] for lane in lanes},
                   "artifact_cohort_requirement": (
                       "JVM and Native Image on the execution host must consume the same inspected main-JAR SHA-256; "
                       "Matching-host qualification covers GNU/Linux x64, macOS arm64 and Windows x64. "
                       "Each scheduled consumer must independently report its realized component evidence."
                       if "mxc-packaging" in selected or any(current[name].get("same_main_jar") for name in selected) else None),
                   "job_plan": checks_registry.jobs_for(event, lanes, languages, release_rehearsal=release_rehearsal)})
    return result


def emit(result):
    data = json.dumps(result, separators=(",", ":"))
    print(data)
    if "GITHUB_OUTPUT" in os.environ:
        with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
            print("plan=" + data, file=output)
    if "GITHUB_STEP_SUMMARY" in os.environ:
        with Path(os.environ["GITHUB_STEP_SUMMARY"]).open("a", encoding="utf-8") as summary:
            print("## MXC check plan\n", file=summary)
            print("Event: `" + result["event"] + "`; head: `" + result["head"] + "`.\n", file=summary)
            print("Scheduled: " + (", ".join(lane["check"] for lane in result["lanes"]) or "none") + ".\n", file=summary)
            if result["release_rehearsal"]:
                print("The release rehearsal assembles and consumes a single Maven candidate on three matching hosts.\n",
                      file=summary)
            if result["artifact_cohort_requirement"]:
                print(result["artifact_cohort_requirement"] + "\n", file=summary)
            for machine, requirements in result["machine_requirements"].items():
                print(f"- Machine `{machine}`: `{json.dumps(requirements, sort_keys=True)}`", file=summary)
            profiles = sorted({profile for lane in result["lanes"] for profile in lane["backends"]})
            if profiles:
                print("\nRequired backend profiles: " + ", ".join(profiles) +
                      ". Tool availability is not positive/negative execution evidence.\n", file=summary)
            if result["codeql_retirements"]:
                print("### CodeQL applicability\n", file=summary)
                print("Retired configuration: `korda/java-kotlin`. Java analysis was not run: "
                      "the exact reviewed FOUNDATION metadata contains no analyzable Java; "
                      "the committed path, mode and SHA-256 proof matched. Active Actions and Python analyses remain required.\n",
                      file=summary)
            if result["deferred"]:
                print("### Product acceptance not run\n", file=summary)
                for name, reason in result["deferred"].items():
                    print(f"- `{name}`: {reason}", file=summary)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", nargs="?", help="base commit of the change")
    parser.add_argument("head", nargs="?", default="HEAD", help="commit that CI builds")
    parser.add_argument("--full", action="store_true", help="select all registered products")
    args = parser.parse_args()
    if not args.full and not args.base:
        parser.error("provide a base commit or use --full")
    try:
        emit(plan_checks(args.base, args.head, full=args.full))
    except (ValueError, KeyError, ET.ParseError, subprocess.CalledProcessError) as exc:
        parser.exit(1, f"Cannot plan module CI: {exc}\n")


if __name__ == "__main__":
    main()
