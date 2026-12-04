import unittest
import xml.etree.ElementTree as ET

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from check_release_pom import check, materialize
from products import GROUP, MAVEN


class ReleasePomTest(unittest.TestCase):
    def setUp(self):
        self.pom = ET.Element(MAVEN + "project")
        for field, value in (("groupId", GROUP), ("artifactId", "mxc"), ("version", "1.0.1")):
            ET.SubElement(self.pom, MAVEN + field).text = value

    def test_accepts_implicit_and_explicit_jar_packaging(self):
        check(self.pom, "mxc", "1.0.1")
        ET.SubElement(self.pom, MAVEN + "packaging").text = "jar"
        check(self.pom, "mxc", "1.0.1")

    def test_requires_literal_tag_coordinates(self):
        for field, value in (("groupId", "io.github.other"), ("artifactId", "other"),
                             ("version", "0-SNAPSHOT"), ("version", "${revision}")):
            with self.subTest(field=field, value=value):
                element = self.pom.find(MAVEN + field)
                original = element.text
                element.text = value
                with self.assertRaisesRegex(ValueError, f"declares {field}="):
                    check(self.pom, "mxc", "1.0.1")
                element.text = original

    def test_rejects_pom_only_packaging(self):
        ET.SubElement(self.pom, MAVEN + "packaging").text = "pom"
        with self.assertRaisesRegex(ValueError, "declares packaging="):
            check(self.pom, "mxc", "1.0.1")

    def test_product_dependency_versions_are_independent_of_other_products(self):
        original = b"""<project xmlns="http://maven.apache.org/POM/4.0.0">
          <groupId>io.github.izuloom.korda</groupId><artifactId>app</artifactId><version>0-SNAPSHOT</version>
          <properties><core.version>0-SNAPSHOT</core.version></properties>
          <dependencyManagement><dependencies><dependency>
            <groupId>${project.groupId}</groupId><artifactId>core</artifactId><version>${core.version}</version>
          </dependency></dependencies></dependencyManagement>
          <dependencies>
            <dependency><groupId>${project.groupId}</groupId><artifactId>core</artifactId></dependency>
            <dependency><groupId>${project.groupId}</groupId><artifactId>external</artifactId><version>1.2.0</version></dependency>
          </dependencies></project>"""
        result = materialize(original, "app", ["core", "app"], "0.1.0")
        pom = ET.fromstring(result)
        self.assertEqual("0.1.0", pom.findtext(MAVEN + "version"))
        self.assertEqual(["0.1.0", "0.1.0", "1.2.0"], [
            dep.findtext(MAVEN + "version") for dep in pom.iter(MAVEN + "dependency")
        ])
        self.assertEqual(result, materialize(result, "app", ["core", "app"], "0.1.0"))
        with self.assertRaisesRegex(ValueError, "outside this product"):
            materialize(original.replace(b"1.2.0", b"0-SNAPSHOT"), "app", ["core", "app"], "0.1.0")


class SdkCandidateVersionTest(unittest.TestCase):
    """Version materialization precedes generation and preserves the sole SDK GAV."""

    def pom(self, version="0-SNAPSHOT", extra=""):
        return (f'<project xmlns="http://maven.apache.org/POM/4.0.0">'
                f'<groupId>{GROUP}</groupId><artifactId>mxc</artifactId>'
                f'<version>{version}</version>{extra}</project>').encode()

    def test_sdk_rejects_parent_and_product_dependencies_in_profiles_or_management(self):
        cases = [
            '<parent><groupId>private</groupId><artifactId>reactor</artifactId><version>1</version></parent>',
            f'<dependencies><dependency><groupId>{GROUP}</groupId><artifactId>mxc-dev</artifactId>'
            '<version>1.0.0</version></dependency></dependencies>',
            f'<dependencies><dependency><groupId> {GROUP} </groupId><artifactId>mxc-runtime</artifactId>'
            '<version>1.0.0</version></dependency></dependencies>',
            f'<dependencies><dependency><groupId>\n {GROUP}\n</groupId><artifactId>mxc-runtime</artifactId>'
            '<version>1.0.0</version></dependency></dependencies>',
            '<properties><product.group>io.github.izuloom.korda</product.group></properties>'
            '<profiles><profile><id>extra</id><dependencyManagement><dependencies><dependency>'
            '<groupId>${product.group}</groupId><artifactId>mxc-bom</artifactId><version>1.0.0</version>'
            '</dependency></dependencies></dependencyManagement></profile></profiles>',
            '<dependencies><dependency><groupId>${unknown.group}</groupId><artifactId>maybe-private</artifactId>'
            '<version>1.0.0</version></dependency></dependencies>',
            '<properties><dep.group>org.example</dep.group></properties>'
            '<profiles><profile><id>runtime</id><activation><activeByDefault>true</activeByDefault></activation>'
            '<properties><dep.group>io.github.izuloom.korda</dep.group></properties></profile></profiles>'
            '<dependencies><dependency><groupId>${dep.group}</groupId><artifactId>mxc-runtime</artifactId>'
            '<version>1.0.0</version></dependency></dependencies>',
        ]
        for extra in cases:
            with self.subTest(extra=extra), self.assertRaises(ValueError):
                materialize(self.pom(extra=extra), "mxc", ["mxc"], "0.2.0")

    def test_candidate_is_stamped_once_and_same_version_is_exactly_idempotent(self):
        original = self.pom()
        candidate = materialize(original, "mxc", ["mxc"], "0.2.37")
        self.assertEqual("0-SNAPSHOT", ET.fromstring(original).findtext(MAVEN + "version"))
        self.assertEqual("0.2.37", ET.fromstring(candidate).findtext(MAVEN + "version"))
        self.assertEqual(candidate, materialize(candidate, "mxc", ["mxc"], "0.2.37"))
        for version in ("0.0.99", "0.2.0", "0.3.0"):
            with self.subTest(version=version), self.assertRaisesRegex(ValueError, "restamp"):
                materialize(candidate, "mxc", ["mxc"], version)

    def test_immutable_hello_cannot_be_materialized_but_temporary_rehearsal_can(self):
        with self.assertRaisesRegex(ValueError, "read-only"):
            materialize(self.pom(), "mxc", ["mxc"], "0.1.0")
        rehearsal = materialize(self.pom(), "mxc", ["mxc"], "0.0.123")
        check(ET.fromstring(rehearsal), "mxc", "0.0.123")
        for version in ("0.2.0-design", "0.2.0-SNAPSHOT", "0.2.0-rc1"):
            with self.subTest(version=version), self.assertRaisesRegex(ValueError, "MAJOR.MINOR.PATCH"):
                materialize(self.pom(), "mxc", ["mxc"], version)

    def test_existing_native_trust_and_java_outputs_prevent_late_stamping(self):
        import tempfile
        from pathlib import Path
        from check_release_pom import check_generation_order
        for relative in ("native-runtime/linux-x86_64/runtime.json", "generated-sources/runtime/RuntimeExpectations.java",
                         "generated-resources/runtime/META-INF/korda-mxc/expected-runtimes.json", "classes/Mxc.class",
                         "mxc-0-SNAPSHOT.jar"):
            with self.subTest(path=relative), tempfile.TemporaryDirectory() as temporary:
                module = Path(temporary)
                output = module / "target" / relative
                output.parent.mkdir(parents=True, exist_ok=True)
                output.write_text("generated")
                with self.assertRaisesRegex(ValueError, "before native manifests"):
                    check_generation_order(module, "0-SNAPSHOT", "0.2.0")
                self.assertEqual("generated", output.read_text())

    def test_same_version_repetition_rejects_contradictory_generated_versions(self):
        import json
        import tempfile
        from pathlib import Path
        from check_release_pom import check_generation_order
        with tempfile.TemporaryDirectory() as temporary:
            module = Path(temporary)
            output = module / "target/native-runtime/linux-x86_64/runtime.json"
            output.parent.mkdir(parents=True)
            output.write_text(json.dumps({"sdkVersion": "0.2.7"}))
            before = output.read_bytes()
            check_generation_order(module, "0.2.7", "0.2.7")
            self.assertEqual(before, output.read_bytes())
            output.write_text(json.dumps({"sdkVersion": "0.2.6"}))
            with self.assertRaisesRegex(ValueError, "sdkVersion"):
                check_generation_order(module, "0.2.7", "0.2.7")
