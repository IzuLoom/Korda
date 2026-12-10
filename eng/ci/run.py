#!/usr/bin/env python3
"""Run exact MXC checks or the registered checks selected from actual Git event bounds."""

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys

from checks import ROOT as PRODUCT_ROOT, execute
from plan import commit, emit, plan_checks
from registry import BOOTSTRAP_CHECKS, CHECKS, MACHINES, lanes_for


def github_bounds():
    kind = os.environ["GITHUB_EVENT_NAME"]
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
    target = "mxc"
    if kind == "pull_request":
        pr = event["pull_request"]
        base, head, target = pr["base"]["sha"], pr["head"]["sha"], pr["base"]["ref"]
    elif kind == "merge_group":
        group = event["merge_group"]
        base, head = group["base_sha"], group["head_sha"]
        target = group["base_ref"].removeprefix("refs/heads/")
    elif kind == "push":
        base, head = event["before"], event["after"]
        if event.get("deleted"):
            raise ValueError("A deleted branch cannot execute product checks")
    elif kind in {"schedule", "workflow_dispatch"}:
        base, head = None, os.environ["GITHUB_SHA"]
    else:
        raise ValueError(f"Unsupported CI event: {kind}")
    return kind, base, head, target


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--check", action="append", choices=sorted(CHECKS))
    modes.add_argument("--all", action="store_true")
    modes.add_argument("--github-event", action="store_true")
    modes.add_argument("--event", choices=["pull_request", "push", "merge_group"])
    parser.add_argument("--base")
    parser.add_argument("--head", default="HEAD")
    parser.add_argument("--target", default="mxc")
    parser.add_argument("--product", choices=["mxc"], help="run the selected checks for this package in one GitHub job")
    parser.add_argument("--machine", choices=sorted(MACHINES), help="execute one declared matching-host lane with --check")
    parser.add_argument("--list", action="store_true", help="print the committed change plan without executing it")
    parser.add_argument("--prepare", action="store_true", help="provision pinned build inputs before the normal prerequisite checks")
    parser.add_argument("--install-system", action="store_true", help="allow normal signed distribution package installation with --prepare")
    args = parser.parse_args()
    if not any((args.check, args.all, args.github_event, args.event)):
        parser.error("select --check, --all, --github-event or --event")
    if args.product and not args.github_event:
        parser.error("--product requires --github-event")
    if args.machine and not args.check:
        parser.error("--machine requires an explicit --check")
    if args.install_system and not args.prepare:
        parser.error("--install-system requires --prepare")
    try:
        if args.check or args.all:
            names = list(dict.fromkeys(args.check or CHECKS))
            if args.list:
                lanes = lanes_for(names)
                if args.machine and args.machine != "linux":
                    if any(args.machine not in CHECKS[name]["machines"] for name in names):
                        raise ValueError("The requested machine is not registered for every selected check")
                    for lane in lanes:
                        lane.update(machine=args.machine, runner=MACHINES[args.machine]["runner"])
                print(json.dumps({"checks": names, "lanes": lanes}))
                return 0
            # Each registered check executes once on this Linux host.
            execution = ([(lane["check"], lane["machine"]) for lane in lanes_for(names)]
                         if args.all else [(name, args.machine) for name in names])
        else:
            if not args.list:
                caller_root = Path(subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()).resolve()
                if caller_root != PRODUCT_ROOT.resolve():
                    raise ValueError("Event execution must run in the product checkout containing this CI runner")
            if args.github_event:
                event, base, head, target = github_bounds()
                checkout = "HEAD"
            else:
                event, base, head, target = args.event, args.base, args.head, args.target
                checkout = None if args.list else "HEAD"
            result = plan_checks(base, head, event=event, target=target, checkout=checkout)
            emit(result)
            if args.list:
                return 0
            if args.product and not any(job["product"] == args.product for job in result["product_jobs"]):
                raise ValueError("No scheduled checks for the requested product")
            execution = [(lane["check"], lane["machine"]) for lane in result["lanes"]]
        preparation = {"prepare_inputs": True, "install_system": args.install_system} if args.prepare else {}
        if args.product and args.prepare:
            from prepare import prepare
            inputs = {name for name, machine in execution} - BOOTSTRAP_CHECKS
            if inputs:
                # Native-only preparation omits jextract. Every other component
                # shares the full pinned dependency set in this package job.
                profile = "mxc-native-build" if inputs == {"mxc-native-build"} else "mxc-abi-generator"
                os.environ.update(prepare(check=profile, install_system=args.install_system))
            preparation = {}
        results = {(name, machine): execute(name, machine=machine, **preparation) for name, machine in execution}
        return 1 if 1 in results.values() else (2 if 2 in results.values() else 0)
    except (KeyError, ValueError, RuntimeError, OSError, subprocess.CalledProcessError) as exc:
        print(f"FAILED CI planning: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
