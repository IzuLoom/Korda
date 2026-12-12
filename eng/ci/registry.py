"""Canonical MXC check names, source ownership and dependency impact.

Inputs: Plan e192383148a7b4090c4dc60727dc378ff7823975 and
Design 59761bcdc01911fa4dd3f87403252e9981da53e5, C07 revision 5.
The literal tables can be read safely from either committed side of a diff;
old rules continue to protect surviving consumers after deletion or renaming.
"""

import ast
import hashlib
from pathlib import PurePosixPath

from products import documentation, git, paths

MACHINES = {
    "macos-aarch64": {"runner": "macos-15", "system": "Darwin", "cpu": "aarch64"},
    # The ordinary package job exercises PTYs with Ubuntu's LXC 6.0.6 complete-write fix.
    "linux": {"runner": "ubuntu-26.04", "system": "Linux"},
    "linux-x86_64": {"runner": "ubuntu-24.04", "system": "Linux", "cpu": "x86_64",
                     "libc": "glibc", "openssl_major": 3},
    "windows-x86_64": {"runner": "windows-2025", "system": "Windows", "cpu": "x86_64"},
}

# Availability is a prerequisite only. The real task driver must independently
# prove each applicable profile's successful allow and matching deny controls.
BACKENDS = {
    "bubblewrap": {"commands": ["bwrap"], "privilege": "usable user/network namespaces and policy helpers"},
    "lxc-unprivileged": {"commands": ["lxc-start", "lxc-stop", "lxc-info", "lxc-create", "lxc-attach", "lxc-destroy", "lxc-ls"],
                         "privilege": "explicit configured unprivileged no-network LXC profile"},
    "lxc-privileged": {"commands": ["lxc-start", "lxc-stop", "lxc-info", "lxc-create", "lxc-attach", "lxc-destroy", "lxc-ls"],
                       "privilege": "explicit authorized privileged LXC network profile"},
}

CHECKS = {'mxc-foundation': {'driver': 'eng/build/check.py',
                    'dependencies': [],
                    'java': True,
                    'graalvm': False,
                    'machines': ['linux', 'macos-aarch64', 'windows-x86_64'],
                    'backends': [],
                    'same_main_jar': False},
 'mxc-ci': {'driver': None,
            'dependencies': ['mxc-foundation'],
            'java': False,
            'graalvm': False,
            'machines': ['linux', 'macos-aarch64'],
            'backends': [],
            'same_main_jar': False},
 'mxc-abi-generator': {'driver': 'tests/abi/check.py',
                       'dependencies': ['mxc-native-build', 'mxc-ci', 'mxc-foundation'],
                       'java': True,
                       'graalvm': False,
                       'machines': ['linux-x86_64', 'macos-aarch64', 'windows-x86_64'],
                       'backends': [],
                       'same_main_jar': False},
 'mxc-native-build': {'driver': 'eng/native/check.py',
                      'dependencies': ['mxc-ci', 'mxc-foundation'],
                      'java': True,
                      'graalvm': False,
                      'machines': ['linux-x86_64', 'macos-aarch64', 'windows-x86_64'],
                      'backends': [],
                      'same_main_jar': False},
 'mxc-loader': {'driver': 'tests/loader/check.py',
                'dependencies': ['mxc-native-build', 'mxc-abi-generator', 'mxc-ci', 'mxc-foundation'],
                'java': True,
                'graalvm': True,
                'machines': ['linux-x86_64', 'macos-aarch64', 'windows-x86_64'],
                'backends': [],
                'same_main_jar': False},
 'mxc-schema': {'driver': 'tests/schema/check.py',
                'dependencies': ['mxc-ci', 'mxc-foundation'],
                'java': True,
                'graalvm': True,
                'machines': ['linux', 'macos-aarch64', 'windows-x86_64'],
                'backends': [],
                'same_main_jar': False},
 'mxc-api': {'driver': 'tests/api/check.py',
             'dependencies': ['mxc-schema', 'mxc-ci', 'mxc-foundation'],
             'java': True,
             'graalvm': False,
             'machines': ['linux', 'macos-aarch64', 'windows-x86_64'],
             'backends': [],
             'same_main_jar': False},
 'mxc-errors': {'driver': 'tests/errors/check.py',
                'dependencies': ['mxc-abi-generator', 'mxc-api', 'mxc-ci', 'mxc-foundation'],
                'java': True,
                'graalvm': False,
                'machines': ['linux-x86_64'],
                'backends': [],
                'same_main_jar': False},
 'mxc-ownership': {'driver': 'tests/lifetime/check.py',
                   'dependencies': ['mxc-abi-generator', 'mxc-loader', 'mxc-ci', 'mxc-foundation'],
                   'java': True,
                   'graalvm': True,
                   'machines': ['linux-x86_64'],
                   'backends': [],
                   'same_main_jar': False},
 'mxc-platform': {'driver': 'tests/platform/check.py',
                  'dependencies': ['mxc-loader', 'mxc-errors', 'mxc-ci', 'mxc-foundation'],
                  'java': True,
                  'graalvm': False,
                  'machines': ['linux-x86_64'],
                  'backends': [],
                  'same_main_jar': False},
 'mxc-container': {'driver': 'tests/container/check.py',
                   'dependencies': ['mxc-api',
                                    'mxc-ownership',
                                    'mxc-schema',
                                    'mxc-platform',
                                    'mxc-errors',
                                    'mxc-ci',
                                    'mxc-foundation'],
                   'java': True,
                   'graalvm': False,
                   'machines': ['linux-x86_64'],
                   'backends': ['lxc-unprivileged', 'lxc-privileged'],
                   'same_main_jar': False},
 'mxc-process': {'driver': 'tests/process/check.py',
                 'dependencies': ['mxc-container',
                                  'mxc-ownership',
                                  'mxc-errors',
                                  'mxc-ci',
                                  'mxc-foundation'],
                 'java': True,
                 'graalvm': False,
                 'machines': ['linux-x86_64'],
                 'backends': ['bubblewrap', 'lxc-unprivileged', 'lxc-privileged'],
                 'same_main_jar': False},
 'mxc-streams': {'driver': 'tests/io/check.py',
                 'dependencies': ['mxc-process', 'mxc-ownership', 'mxc-ci', 'mxc-foundation'],
                 'java': True,
                 'graalvm': True,
                 'machines': ['linux-x86_64'],
                 'backends': ['bubblewrap', 'lxc-unprivileged', 'lxc-privileged'],
                 'same_main_jar': False},
 'mxc-async': {'driver': 'tests/async/check.py',
               'dependencies': ['mxc-process',
                                'mxc-streams',
                                'mxc-ownership',
                                'mxc-ci',
                                'mxc-foundation'],
               'java': True,
               'graalvm': True,
               'machines': ['linux-x86_64'],
               'backends': ['bubblewrap', 'lxc-unprivileged', 'lxc-privileged'],
               'same_main_jar': False},
 'mxc-pty': {'driver': 'tests/pty/check.py',
             'dependencies': ['mxc-process', 'mxc-streams', 'mxc-async', 'mxc-ci', 'mxc-foundation'],
             'java': True,
             'graalvm': True,
             'machines': ['linux-x86_64'],
             'backends': ['bubblewrap', 'lxc-unprivileged', 'lxc-privileged'],
             'same_main_jar': False},
 'mxc-policy': {'driver': 'tests/policy/check.py',
                'dependencies': ['mxc-schema',
                                 'mxc-container',
                                 'mxc-platform',
                                 'mxc-ci',
                                 'mxc-foundation'],
                'java': True,
                'graalvm': False,
                'machines': ['linux-x86_64'],
                'backends': ['bubblewrap', 'lxc-unprivileged', 'lxc-privileged'],
                'same_main_jar': False},
 'mxc-telemetry': {'driver': 'tests/diagnostics/check.py',
                   'dependencies': ['mxc-abi-generator',
                                    'mxc-ownership',
                                    'mxc-errors',
                                    'mxc-ci',
                                    'mxc-foundation'],
                   'java': True,
                   'graalvm': True,
                   'machines': ['linux-x86_64'],
                   'backends': [],
                   'same_main_jar': False},
 'mxc-dev': {'driver': 'tests/dev/check.py',
             'dependencies': ['mxc-api', 'mxc-schema', 'mxc-container', 'mxc-ci', 'mxc-foundation'],
             'java': True,
             'graalvm': True,
             'machines': ['linux-x86_64'],
             'backends': ['bubblewrap', 'lxc-unprivileged', 'lxc-privileged'],
             'same_main_jar': False},
 'mxc-aot': {'driver': 'tests/native-image/check.py',
             'dependencies': ['mxc-loader',
                              'mxc-abi-generator',
                              'mxc-schema',
                              'mxc-async',
                              'mxc-pty',
                              'mxc-telemetry',
                              'mxc-dev',
                              'mxc-ci',
                              'mxc-foundation'],
             'java': True,
             'graalvm': True,
             'machines': ['linux-x86_64'],
             'backends': ['bubblewrap', 'lxc-unprivileged', 'lxc-privileged'],
             'same_main_jar': True},
 'mxc-consumers': {'driver': 'tests/consumer/check.py',
                   'dependencies': ['mxc-api', 'mxc-schema', 'mxc-dev', 'mxc-ci', 'mxc-foundation'],
                   'java': True,
                   'graalvm': False,
                   'machines': ['linux', 'macos-aarch64', 'windows-x86_64'],
                   'backends': [],
                   'same_main_jar': False},
 'mxc-jvm-tests': {'driver': 'tests/integration/jvm/check.py',
                   'dependencies': ['mxc-process',
                                    'mxc-streams',
                                    'mxc-async',
                                    'mxc-pty',
                                    'mxc-policy',
                                    'mxc-telemetry',
                                    'mxc-dev',
                                    'mxc-ci',
                                    'mxc-foundation'],
                   'java': True,
                   'graalvm': False,
                   'machines': ['linux-x86_64'],
                   'backends': ['bubblewrap', 'lxc-unprivileged', 'lxc-privileged'],
                   'same_main_jar': True},
 'mxc-linux-tests': {'driver': 'tests/integration/linux/check.py',
                     'dependencies': ['mxc-jvm-tests',
                                      'mxc-policy',
                                      'mxc-aot',
                                      'mxc-ci',
                                      'mxc-foundation'],
                     'java': True,
                     'graalvm': True,
                     'machines': ['linux-x86_64'],
                     'backends': ['bubblewrap', 'lxc-unprivileged', 'lxc-privileged'],
                     'same_main_jar': True},
 'mxc-security-tests': {'driver': 'tests/security/check.py',
                        'dependencies': ['mxc-linux-tests',
                                         'mxc-policy',
                                         'mxc-loader',
                                         'mxc-ci',
                                         'mxc-foundation'],
                        'java': True,
                        'graalvm': True,
                        'machines': ['linux-x86_64'],
                        'backends': ['bubblewrap', 'lxc-unprivileged', 'lxc-privileged'],
                        'same_main_jar': True},
 'mxc-performance': {'driver': 'tests/performance/check.py',
                     'dependencies': ['mxc-linux-tests', 'mxc-aot', 'mxc-ci', 'mxc-foundation'],
                     'java': True,
                     'graalvm': True,
                     'machines': ['linux-x86_64'],
                     'backends': ['bubblewrap', 'lxc-unprivileged', 'lxc-privileged'],
                     'same_main_jar': True},
 'mxc-packaging': {'driver': 'eng/package/check.py',
                   'dependencies': ['mxc-native-build',
                                    'mxc-loader',
                                    'mxc-aot',
                                    'mxc-consumers',
                                    'mxc-ci',
                                    'mxc-foundation'],
                   'java': True,
                   'graalvm': True,
                   'machines': ['linux', 'macos-aarch64', 'windows-x86_64'],
                   'backends': [],
                   'same_main_jar': False},
 'mxc-compatibility': {'driver': 'tests/compatibility/check.py',
                       'dependencies': ['mxc-abi-generator',
                                        'mxc-schema',
                                        'mxc-dev',
                                        'mxc-packaging',
                                        'mxc-ci',
                                        'mxc-foundation'],
                       'java': True,
                       'graalvm': True,
                       'machines': ['linux'],
                       'backends': [],
                       'same_main_jar': False},
 'mxc-consumer-docs': {'driver': 'tests/consumer/documentation/check.py',
                       'dependencies': ['mxc-api',
                                        'mxc-consumers',
                                        'mxc-packaging',
                                        'mxc-dev',
                                        'mxc-ci',
                                        'mxc-foundation'],
                       'java': True,
                       'graalvm': True,
                       'machines': ['linux-x86_64'],
                       'backends': ['bubblewrap'],
                       'same_main_jar': False},
 'mxc-review': {'driver': 'eng/release/check-review.py',
                'dependencies': ['mxc-security-tests',
                                 'mxc-performance',
                                 'mxc-compatibility',
                                 'mxc-consumer-docs',
                                 'mxc-ci',
                                 'mxc-foundation'],
                'java': True,
                'graalvm': False,
                'machines': ['linux'],
                'backends': [],
                'same_main_jar': False},
 'mxc-release-acceptance': {'driver': 'eng/release/check.py',
                            'dependencies': ['mxc-review', 'mxc-packaging', 'mxc-ci', 'mxc-foundation'],
                            'java': True,
                            'graalvm': True,
                            'machines': ['linux'],
                            'backends': [],
                            'same_main_jar': True}}

PATH_RULES = [('pom.xml', ['mxc-foundation']),
 ('modules/mxc/pom.xml', ['mxc-foundation']),
 ('modules/mxc/src/main/java/module-info.java', ['mxc-foundation']),
 ('eng/build/toolchains.md', ['mxc-foundation']),
 ('eng/build/check.py', ['mxc-foundation']),
 ('eng/build/commands.py', ['mxc-foundation']),
 ('mvnw', ['mxc-foundation']),
 ('.mvn/', ['mxc-foundation']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/HelloWorld.java', ['mxc-foundation']),
 ('modules/mxc/src/test/java/io/github/izuloom/korda/mxc/HelloWorldTest.java', ['mxc-foundation']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/package-info.java', ['mxc-foundation']),
 ('mvnw.cmd', ['mxc-foundation']),
 ('products.json', ['mxc-ci']),
 ('eng/ci/', ['mxc-ci']),
 ('scripts/ci/', ['mxc-ci']),
 ('.github/workflows/', ['mxc-ci']),
 ('eng/generate/abi/', ['mxc-abi-generator']),
 ('tests/abi/', ['mxc-abi-generator']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/ffi/generated/', ['mxc-abi-generator']),
 ('eng/native/', ['mxc-native-build']),
 ('tests/native-build/', ['mxc-native-build']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/loading/', ['mxc-loader']),
 ('eng/generate/runtime/', ['mxc-loader']),
 ('tests/loader/', ['mxc-loader']),
 ('eng/generate/schema/', ['mxc-schema']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/config/', ['mxc-schema']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/json/', ['mxc-schema']),
 ('tests/schema/', ['mxc-schema']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/*.java', ['mxc-api']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/spi/', ['mxc-api']),
 ('tests/api/', ['mxc-api']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/errors/', ['mxc-errors']),
 ('tests/errors/', ['mxc-errors']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/lifetime/', ['mxc-ownership']),
 ('tests/lifetime/', ['mxc-ownership']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/platform/', ['mxc-platform']),
 ('tests/platform/', ['mxc-platform']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/container/', ['mxc-container']),
 ('tests/container/', ['mxc-container']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/process/', ['mxc-process']),
 ('tests/process/', ['mxc-process']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/io/', ['mxc-streams']),
 ('tests/io/', ['mxc-streams']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/async/', ['mxc-async']),
 ('tests/async/', ['mxc-async']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/pty/', ['mxc-pty']),
 ('tests/pty/', ['mxc-pty']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/policy/', ['mxc-policy']),
 ('tests/policy/', ['mxc-policy']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/diagnostics/', ['mxc-telemetry']),
 ('tests/diagnostics/', ['mxc-telemetry']),
 ('modules/mxc/src/main/java/io/github/izuloom/korda/mxc/dev/', ['mxc-dev']),
 ('tests/dev/', ['mxc-dev']),
 ('modules/mxc/src/main/resources/META-INF/native-image/', ['mxc-aot']),
 ('eng/generate/native-image/', ['mxc-aot']),
 ('tests/native-image/', ['mxc-aot']),
 ('tests/consumer/java/', ['mxc-consumers']),
 ('tests/consumer/kotlin/', ['mxc-consumers']),
 ('tests/consumer/negative/', ['mxc-consumers']),
 ('tests/consumer/check.py', ['mxc-consumers']),
 ('tests/jvm/', ['mxc-jvm-tests']),
 ('tests/integration/jvm/', ['mxc-jvm-tests']),
 ('tests/abi/metadata.py', ['mxc-native-build']),
 ('tests/integration/parity/upstream.py', ['mxc-native-build']),
 ('tests/io/posix_probe.c', ['mxc-native-build']),
 ('tests/consumer/runtime_host.py', ['mxc-loader', 'mxc-consumers', 'mxc-packaging', 'mxc-aot']),
 ('tests/integration/macos/', ['mxc-native-build']),
 ('tests/integration/windows/check.py', ['mxc-native-build']),
 ('tests/integration/windows/consumer.py', ['mxc-packaging']),
 ('tests/integration/windows/', ['mxc-packaging']),
 ('tests/integration/linux/', ['mxc-linux-tests']),
 ('tests/integration/parity/', ['mxc-linux-tests']),
 ('tests/security/', ['mxc-security-tests']),
 ('tests/performance/', ['mxc-performance']),
 ('modules/mxc/src/main/resources/META-INF/LICENSE', ['mxc-packaging']),
 ('modules/mxc/src/main/resources/META-INF/NOTICE', ['mxc-packaging']),
 ('modules/mxc/src/main/resources/META-INF/licenses/', ['mxc-packaging']),
 ('eng/package/', ['mxc-packaging']),
 ('eng/package/candidate_identity.py', ['mxc-loader', 'mxc-schema', 'mxc-api', 'mxc-ownership', 'mxc-consumers']),
 ('tests/consumer/package/', ['mxc-packaging']),
 ('tests/compatibility/', ['mxc-compatibility']),
 ('eng/compatibility/', ['mxc-compatibility']),
 ('docs/consumers/', ['mxc-consumer-docs']),
 ('tests/consumer/documentation/', ['mxc-consumer-docs']),
 ('docs/reviews/', ['mxc-review']),
 ('eng/release/check-review.py', ['mxc-review']),
 ('eng/release/', ['mxc-release-acceptance']),
 ('docs/releases/', ['mxc-release-acceptance']),
 ('docs/releasing.md', ['mxc-release-acceptance']),
 ('LICENSE', ['mxc-packaging']),
 ('upstream/', ['mxc-native-build', 'mxc-abi-generator']),
 ('eng/generate/abi/', ['mxc-native-build']),
 ('modules/mxc/src/main/resources/META-INF/korda-mxc/', ['mxc-loader', 'mxc-packaging'])]

# Plan fixes these identities independently of the editable dependency and
# ownership tables. Removing a handler and its registry entry must fail before
# old/new impact closures can discard the removed check.
REQUIRED_CHECKS = frozenset({
    "mxc-abi-generator", "mxc-aot", "mxc-api", "mxc-async", "mxc-ci",
    "mxc-compatibility", "mxc-consumer-docs", "mxc-consumers", "mxc-container",
    "mxc-dev", "mxc-errors", "mxc-foundation", "mxc-jvm-tests", "mxc-linux-tests",
    "mxc-loader", "mxc-native-build", "mxc-ownership", "mxc-packaging",
    "mxc-performance", "mxc-platform", "mxc-policy", "mxc-process", "mxc-pty",
    "mxc-release-acceptance", "mxc-review", "mxc-schema", "mxc-security-tests",
    "mxc-streams", "mxc-telemetry",
})

BOOTSTRAP_CHECKS = {"mxc-foundation", "mxc-ci"}
INTEGRATION_BRANCHES = {"mxc", "main"}
REHEARSAL_TARGETS = ("linux-x86_64", "macos-aarch64", "windows-x86_64")
REHEARSAL_NAME = "Release rehearsal"
RELEASE_CONTROLS = (
    ".github/actions/mxc-release/",
    ".github/workflows/build.yml",
    ".github/workflows/release.yml",
    ".github/workflows/release-tag.yml",
    "eng/release/",
    "eng/ci/check_release_pom.py",
    "eng/ci/product_release.py",
    "eng/ci/release_notes.py",
    "eng/ci/release_tag.py",
    "eng/ci/sync_product_choices.py",
    "eng/ci/tests/test_product_release.py",
    "eng/ci/tests/test_release*.py",
    "scripts/ci/check_release_pom.py",
    "scripts/ci/product_release.py",
    "scripts/ci/release_notes.py",
    "scripts/ci/release_tag.py",
    "scripts/ci/set-release-version.sh",
    "scripts/ci/sync_product_choices.py",
    "scripts/ci/test_product_release.py",
    "scripts/ci/test_release*.py",
)
# These remain explicit fail-closed commands. Their final evidence consumes the
# integrated component results, so ordinary source PRs cannot preaccept them.
POST_INTEGRATION_CHECKS = {"mxc-review", "mxc-release-acceptance"}
FOUNDATION_FILES = {
    "pom.xml", "modules/mxc/pom.xml", "mvnw", "mvnw.cmd", "products.json",
    "modules/mxc/src/main/java/module-info.java",
    "modules/mxc/src/main/java/io/github/izuloom/korda/mxc/package-info.java",
}
LEGACY_HELLO = {
    "modules/mxc/src/main/java/io/github/izuloom/korda/mxc/HelloWorld.java",
    "modules/mxc/src/test/java/io/github/izuloom/korda/mxc/HelloWorldTest.java",
}
BOOTSTRAP_PREFIXES = (".mvn/", "eng/build/", "eng/ci/", "scripts/ci/", ".github/workflows/")
JAVA_SUFFIXES = (".java", ".kt", ".kts")
RETIRED_JAVA_CONFIGURATION = "korda/java-kotlin"
# CodeQL 2.27.6 actually attempted these reviewed FOUNDATION inputs and exited
# with no analyzable Java. Match committed bytes, not Java lexical heuristics:
# even package-info.java can hide types or Unicode escapes that change meaning.
BOOTSTRAP_JAVA_SHA256 = {
    "modules/mxc/src/main/java/module-info.java":
        "46296687f41c7047f5ac1d13ce87cf6966eb2b5dc9a789ac097451a8c95d342f",
    "modules/mxc/src/main/java/io/github/izuloom/korda/mxc/package-info.java":
        "ef6d0a475ec0ea1d187ab2a6508eb9de5d0aba9e9cd0fc977c55236c3d2eb05f",
}


def matches(path, pattern):
    if pattern.endswith("/"):
        return path.startswith(pattern)
    if "*" in pattern:
        return PurePosixPath(path).match(pattern)
    return path == pattern


def read_registry(revision):
    source = "eng/ci/registry.py"
    if not git("ls-tree", revision, "--", source):
        # The preceding Hello bootstrap did not have a component registry.
        return CHECKS, PATH_RULES, MACHINES
    parsed = ast.parse(git("cat-file", "blob", revision + ":" + source))
    values = {}
    for node in parsed.body:
        if isinstance(node, ast.Assign):
            for name in node.targets:
                if isinstance(name, ast.Name) and name.id in {"CHECKS", "PATH_RULES", "MACHINES", "BACKENDS"}:
                    values[name.id] = ast.literal_eval(node.value)
    checks, rules = values["CHECKS"], values["PATH_RULES"]
    machines = values.get("MACHINES", {"linux": MACHINES["linux"]})
    backends = values.get("BACKENDS", {})
    if (not isinstance(checks, dict) or not isinstance(rules, list)
            or not isinstance(machines, dict) or not isinstance(backends, dict)):
        raise ValueError("The committed CI registry must contain literal check and path tables")
    if set(checks) != REQUIRED_CHECKS:
        missing = sorted(REQUIRED_CHECKS - checks.keys())
        unknown = sorted(checks.keys() - REQUIRED_CHECKS)
        raise ValueError(f"The committed CI registry must retain all 29 Plan check identities; "
                         f"missing={missing}, unknown={unknown}")
    for name, spec in checks.items():
        if not name.startswith("mxc-") or not isinstance(spec, dict):
            raise ValueError("Invalid registered MXC check")
        if set(spec["dependencies"]) - set(checks):
            raise ValueError(f"Unknown dependency of {name}")
        profiles = spec.get("machines", ["linux"])
        if not profiles or len(profiles) != len(set(profiles)) or set(profiles) - machines.keys():
            raise ValueError(f"Unknown or duplicate machine profile for {name}")
        if set(spec.get("backends", [])) - backends.keys():
            raise ValueError(f"Unknown backend prerequisite for {name}")
    for pattern, owners in rules:
        if not isinstance(pattern, str) or set(owners) - set(checks):
            raise ValueError("Invalid source-to-check ownership")
    return checks, rules, machines


def lanes_for(names, checks=None, machines=None):
    checks = CHECKS if checks is None else checks
    machines = MACHINES if machines is None else machines
    lanes = []
    for name in sorted(set(names)):
        spec = checks[name]
        profiles = ["linux"]
        profiles.extend(profile for profile in spec["machines"] if machines[profile]["system"] != "Linux")
        for machine in profiles:
            lanes.append({"check": name, "machine": machine, "runner": machines[machine]["runner"],
                          "java": spec["java"],
                          "graalvm": spec["graalvm"], "backends": spec.get("backends", []),
                          "same_main_jar": spec.get("same_main_jar", False)})
    return lanes


def product_jobs(lanes):
    """Group only checks that need the same locally produced artifacts."""
    jobs = {}
    for lane in lanes:
        name, machine = lane["check"], lane["machine"]
        source_check = name in BOOTSTRAP_CHECKS or name == "mxc-schema"
        component = name if source_check else "mxc-candidate"
        key = component + "-" + machine
        if key not in jobs:
            jobs[key] = {"product": "mxc", "id": key, "machine": machine, "runner": lane["runner"],
                         "checks": [], "java": False, "graalvm": False}
        job = jobs[key]
        job["checks"].append(name)
        job["java"] |= lane["java"]
        job["graalvm"] |= lane["graalvm"]
    return list(jobs.values())


def classify(changed, checks, rules):
    roots = set()
    for path in changed:
        selected = path_owners(path, rules)
        if selected:
            roots.update(selected)
        elif not documentation(path):
            # Unknown build/source input is conservative until its owner registers it.
            roots.update(checks)
    return roots


def closure(roots, checks):
    selected = set(roots)
    while True:
        added = {name for name, spec in checks.items() if selected.intersection(spec["dependencies"])} - selected
        if not added:
            return selected
        selected.update(added)


def release_control(path):
    return not documentation(path) and any(matches(path, pattern) for pattern in RELEASE_CONTROLS)


def path_owners(path, rules):
    owners = {owner for pattern, registered in rules if matches(path, pattern) for owner in registered}
    if release_control(path):
        return {"mxc-ci"} | (owners & POST_INTEGRATION_CHECKS)
    return owners


def affected_checks(changed, checks, rules):
    # Release controls do not drive the ordinary product fixture builders.
    # Their own control tests and reusable rehearsal cover the changed path.
    release = [path for path in changed if release_control(path)]
    ordinary = [path for path in changed if not release_control(path)]
    return closure(classify(ordinary, checks, rules), checks) | classify(release, checks, rules)


def files_at(revision):
    return set(paths("ls-tree", "-rz", "--name-only", revision)) if revision else set()


def bootstrap_path(path, head_files):
    if path in LEGACY_HELLO:
        return path not in head_files  # Only the two original deletions are authorized.
    if path in FOUNDATION_FILES or path.startswith(BOOTSTRAP_PREFIXES):
        return True
    return documentation(path) and not path.startswith(("docs/consumers/", "docs/releases/", "docs/reviews/"))


def real_component(path):
    if path in FOUNDATION_FILES or path in LEGACY_HELLO or path.startswith(BOOTSTRAP_PREFIXES):
        return False
    return path.startswith(("modules/mxc/src/", "tests/", "eng/"))


def bootstrap_change(changed, before_files, head_files):
    # This bounded exception allows FOUNDATION to integrate before API/Schema/Dev.
    # Any real component in either tree, including a deleted driver, disables it.
    return (not any(real_component(path) for path in before_files | head_files)
            and all(bootstrap_path(path, head_files) for path in changed))


def component_inputs(files, checks, rules):
    """Find actual committed inputs without treating shared scaffolding as SDKs."""
    inputs = {name: set() for name in checks}
    for name, spec in checks.items():
        if spec["driver"] in files:
            inputs[name].add(spec["driver"])
    for path in files:
        if (not real_component(path)
                and not path.startswith(("docs/consumers/", "docs/reviews/", "docs/releases/", "upstream/"))):
            continue
        for pattern, owners in rules:
            if matches(path, pattern):
                for owner in owners:
                    if owner in inputs:
                        inputs[owner].add(path)
    return {name: sorted(paths) for name, paths in inputs.items()}


def integration_deferred(selected, roots, changed, before_files, head_files, previous, current, previous_rules, current_rules):
    """Keep every actual consumer required; record future and formal stages."""
    old_inputs = component_inputs(before_files, previous, previous_rules)
    new_inputs = component_inputs(head_files, current, current_rules)
    present = BOOTSTRAP_CHECKS | {name for name in current if old_inputs.get(name) or new_inputs.get(name)}
    unknown = any(not documentation(path) and not release_control(path) and not any(matches(path, pattern)
                  for pattern, _ in previous_rules + current_rules) for path in changed)
    deferred = {}
    evidence = {name: {"before_inputs": old_inputs.get(name, []), "head_inputs": new_inputs.get(name, []),
                      "direct_owner_changed": name in roots,
                      "before_rules": sorted(pattern for pattern, owners in previous_rules if name in owners),
                      "head_rules": sorted(pattern for pattern, owners in current_rules if name in owners),
                      "stage": "required_integration"} for name in sorted(selected)}
    for name in sorted(selected):
        if name in POST_INTEGRATION_CHECKS:
            old_driver = previous.get(name, {}).get("driver")
            new_driver = current[name]["driver"]
            if old_driver in before_files and new_driver not in head_files:
                continue  # Deleting or moving a required handler never hides it.
            deferred[name] = "not_run: formal post-integration acceptance; explicit --check/--all still required"
            evidence[name]["stage"] = "formal_post_integration"
        elif name not in present and name not in roots and not unknown:
            deferred[name] = "not_run: future component has no owned source, tests or driver in either committed tree"
            evidence[name]["stage"] = "future_absent_in_both_trees"
    return deferred, evidence


def reviewed_java_metadata(revision, head_files):
    """Prove the exact reviewed metadata-only input set from immutable objects."""
    if {path for path in head_files if path.endswith(JAVA_SUFFIXES)} != set(BOOTSTRAP_JAVA_SHA256):
        return False
    for path, digest in BOOTSTRAP_JAVA_SHA256.items():
        entries = git("ls-tree", "-z", revision, "--", path).split(b"\0")
        if len(entries) != 2 or entries[-1]:
            return False
        metadata, actual_path = entries[0].split(b"\t", 1)
        mode, kind, object_id = metadata.split()
        if mode != b"100644" or kind != b"blob" or actual_path != path.encode():
            return False
        if hashlib.sha256(git("cat-file", "blob", object_id.decode())).hexdigest() != digest:
            return False
    return True


def languages_for(head_files, selected, *, metadata_only=False):
    if not selected:
        return []
    languages = ["actions", "python"]
    # Any source or metadata drift restores normal Java analysis. The sole
    # exception is the exact committed metadata proof above within bootstrap.
    if not metadata_only and any(path.endswith(JAVA_SUFFIXES) for path in head_files):
        languages.append("java-kotlin")
    return sorted(languages)


def jobs_for(event, lanes, languages, *, release_rehearsal=False):
    required = ["Plan module checks", "security / Secret scan"]
    skips = []
    if event == "pull_request":
        required.append("security / Dependency review")
    else:
        skips.append("security / Dependency review")
    if lanes:
        required.extend(f"Check {job['id']}" for job in product_jobs(lanes))
    else:
        skips.append("Check ${{ matrix.id }}")
    if languages:
        required.extend(f"security / CodeQL ({language})" for language in languages)
    else:
        skips.append("security / CodeQL (${{ matrix.language }})")
    if release_rehearsal:
        required.extend(f"{REHEARSAL_NAME} / {name}" for name in (
            "Stamp release version",
            *(f"Native ({target})" for target in REHEARSAL_TARGETS),
            "Assemble Maven package",
            *(f"Consume ({target})" for target in REHEARSAL_TARGETS),
            "Verify release",
        ))
    else:
        skips.append(REHEARSAL_NAME)
    return {"required": sorted(required), "allowed_skips": sorted(skips),
            "groups": {"plan": "success", "checks": "success" if lanes else "skipped", "security": "success",
                       "rehearsal": "success" if release_rehearsal else "skipped"}}
