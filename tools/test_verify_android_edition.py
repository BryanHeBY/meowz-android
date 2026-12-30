import importlib.util
import sys
import unittest
from pathlib import Path

MODULE_PATH = Path(__file__).with_name("verify-android-edition.py")
sys.path.insert(0, str(MODULE_PATH.resolve().parent))
SPEC = importlib.util.spec_from_file_location("verify_android_edition", MODULE_PATH)
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)


VALID_MANIFEST = """
N: android=http://schemas.android.com/apk/res/android
  E: manifest (line=2)
    A: package="io.github.bryanheby.meowz.ksu" (Raw: "io.github.bryanheby.meowz.ksu")
    E: application (line=7)
      A: android:allowBackup(0x01010280)=(type 0x12)0x0
      A: android:networkSecurityConfig(0x01010527)=@0x7f110002
"""

VALID_RESOURCES = """
Package Groups (1)
Package Group 0 id=0x7f packageCount=1 name=io.github.bryanheby.meowz.ksu
  type 16 configCount=1 entryCount=4
    spec resource 0x7f110002 io.github.bryanheby.meowz.ksu:xml/ksu_network_security_config: flags=0x00000000
    config (default):
      resource 0x7f110002 io.github.bryanheby.meowz.ksu:xml/ksu_network_security_config: t=0x03 d=0x00000123 (s=0x0008 r=0x00)
        (string8) "res/xml/ksu_network_security_config.xml"
"""

VALID_NSC_XML = """
E: network-security-config (line=2)
  E: base-config (line=3)
    A: cleartextTrafficPermitted=(type 0x12)0x0
  E: domain-config (line=4)
    A: cleartextTrafficPermitted=(type 0x12)0xffffffff
    E: domain (line=5)
      A: includeSubdomains=(type 0x12)0x0
      T: 'meowz.local'
"""


class VerifyAndroidEditionTest(unittest.TestCase):
    def test_valid_manifest_resources_and_nsc_pass(self):
        res_id = MOD.verify_ksu_manifest_network_security(VALID_MANIFEST)
        self.assertEqual("0x7f110002", res_id)
        paths = MOD.extract_resource_xml_paths(VALID_RESOURCES, res_id)
        self.assertEqual(["res/xml/ksu_network_security_config.xml"], paths)
        MOD.verify_ksu_network_security_xml(VALID_NSC_XML)
        # Verify real `aapt dump xmltree` format (`C: "meowz.local"`).
        MOD.verify_ksu_network_security_xml(VALID_NSC_XML.replace("T: 'meowz.local'", 'C: "meowz.local"'))

    def test_missing_manifest_nsc_fails(self):
        manifest = VALID_MANIFEST.replace("android:networkSecurityConfig(0x01010527)=@0x7f110002", "")
        with self.assertRaises(SystemExit):
            MOD.verify_ksu_manifest_network_security(manifest)

    def test_uses_cleartext_traffic_true_fails(self):
        manifest = VALID_MANIFEST.replace(
            "android:networkSecurityConfig",
            "android:usesCleartextTraffic(0x010104ec)=(type 0x12)0xffffffff\n      A: android:networkSecurityConfig",
        )
        with self.assertRaises(SystemExit):
            MOD.verify_ksu_manifest_network_security(manifest)

    def test_missing_base_config_fails(self):
        xml = """
E: network-security-config (line=2)
  E: domain-config (line=4)
    A: cleartextTrafficPermitted=(type 0x12)0xffffffff
    E: domain (line=5)
      A: includeSubdomains=(type 0x12)0x0
      T: 'meowz.local'
"""
        with self.assertRaises(SystemExit):
            MOD.verify_ksu_network_security_xml(xml)

    def test_base_config_true_fails(self):
        with self.assertRaises(SystemExit):
            MOD.verify_ksu_network_security_xml(
                VALID_NSC_XML.replace("0x0", "0xffffffff", 1)
            )

    def test_extra_domain_fails(self):
        xml = VALID_NSC_XML + """    E: domain (line=6)
      A: includeSubdomains=(type 0x12)0x0
      T: '127.0.0.1'
"""
        with self.assertRaises(SystemExit):
            MOD.verify_ksu_network_security_xml(xml)

    def test_include_subdomains_true_fails(self):
        xml = VALID_NSC_XML.replace(
            "includeSubdomains=(type 0x12)0x0",
            "includeSubdomains=(type 0x12)0xffffffff",
        )
        with self.assertRaises(SystemExit):
            MOD.verify_ksu_network_security_xml(xml)

    def test_wrong_xml_root_fails(self):
        with self.assertRaises(SystemExit):
            MOD.verify_ksu_network_security_xml("E: paths (line=1)\n")

    def test_multiple_config_variants_extracted(self):
        res = VALID_RESOURCES + """    config v28:
      resource 0x7f110002 io.github.bryanheby.meowz.ksu:xml/ksu_network_security_config: t=0x03 d=0x00000124 (s=0x0008 r=0x00)
        (string8) "res/xml-v28/ksu_network_security_config.xml"
"""
        self.assertEqual(
            ["res/xml-v28/ksu_network_security_config.xml", "res/xml/ksu_network_security_config.xml"],
            MOD.extract_resource_xml_paths(res, "0x7f110002"),
        )


if __name__ == "__main__":
    unittest.main()
