"""Observe the registered compatibility dependencies on the exact candidate and host scope."""

import json
import os
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/ci"))
from checks import execute
from registry import CHECKS
sys.path.insert(0, str(ROOT))
from eng.package.candidate_identity import verify_candidate

DEPENDENCIES = ("mxc-abi-generator", "mxc-loader", "mxc-packaging", "mxc-aot")
PROFILES = ("full", "local-linux-integration", "hosted-linux-integration")


def run_nested(check):
    profile = os.environ.get("MXC_CI_VALIDATION_PROFILE", "full")
    if check not in DEPENDENCIES or profile not in PROFILES:
        raise ValueError("Unknown compatibility dependency or validation profile")
    jar = Path(os.environ["MXC_CANDIDATE_JAR"])
    identity = dict(sha256=os.environ["MXC_CANDIDATE_SHA256"], pom=os.environ["MXC_CANDIDATE_POM"],
                    version=os.environ["MXC_CANDIDATE_VERSION"])
    verify_candidate(jar, **identity)
    options = {}
    if profile != "full":
        options.update(current_linux=True, unprivileged_lxc_blocker=os.environ.get("MXC_CI_LXC_PROVISIONING_RESULT"))
    if profile == "hosted-linux-integration":
        blockers = json.loads(os.environ["MXC_CI_HOSTED_BACKEND_BLOCKERS"])
        if not isinstance(blockers, dict):
            raise ValueError("Expected the hosted package prerequisite observations")
        options["hosted_blockers"] = blockers
    # The public --check command calls the same dispatcher with its default
    # strict options. Its subprocess receives this candidate and its own scope.
    observations = []
    status = execute(check, observe_driver=observations.append, **options)
    verify_candidate(jar, **identity)
    if len(observations) != 1:
        raise ValueError("Expected one actual dispatcher observation for " + check)
    return status, observations[0]


def verdict(profile, axes_only, results, observed):
    if profile not in PROFILES:
        raise ValueError("Unknown compatibility validation profile")
    if any(code not in (0, 2) for code in results.values()):
        return 1, "failed", False
    if 2 in results.values():
        return 2, "blocked", False
    if not {"packaged-runtime", "compiled-schema-jvm"} <= results.keys():
        return 1, "failed", False
    if axes_only:
        return 0, "mechanism_verified", False
    for check in DEPENDENCIES:
        record = observed.get(check, {})
        if (results.get(check) != 0 or not record.get("started") or record.get("driverExit") != 0
                or record.get("validationProfile") != profile):
            return 1, "failed", False
        selected = set(record["selectedBackends"])
        deferred = set(record["deferredBackends"])
        if (selected & deferred or selected | deferred != set(CHECKS[check]["backends"]) or
                (profile == "full" and (deferred or record["missingBackendCommands"]))):
            return 1, "failed", False
    if profile != "full":
        return 0, profile.split("-")[0] + "_runnable_cases_executed", False
    return 0, "product_verified", True
