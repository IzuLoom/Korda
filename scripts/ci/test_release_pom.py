import unittest
import xml.etree.ElementTree as ET

from check_release_pom import check
from plan import GROUP, MAVEN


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
