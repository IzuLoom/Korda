import unittest
import xml.etree.ElementTree as ET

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
