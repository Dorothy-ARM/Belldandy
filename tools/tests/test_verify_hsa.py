from pathlib import Path
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import verify_hsa


class VerifyHsaGuardrailTest(unittest.TestCase):
    def test_current_repository_passes_verify_hsa(self):
        verify_hsa.verify()

    def test_xml_resource_guard_detects_removed_or_mutated_plurals_and_attributes(self):
        upstream = """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">Hoshi</string>
    <string name="deck" comment="Deck label">Deck</string>
    <plurals name="statistics_days_value">
        <item quantity="one">%1$d day</item>
        <item quantity="other">%1$d days</item>
    </plurals>
</resources>
"""
        extended = upstream.replace(
            "</resources>",
            '    <string name="belldandy_extra">Extra</string>\n</resources>',
        )
        verify_hsa.verify_resources_xml(upstream, extended)

        missing_plurals = upstream.replace(
            """    <plurals name="statistics_days_value">
        <item quantity="one">%1$d day</item>
        <item quantity="other">%1$d days</item>
    </plurals>\n""",
            "",
        )
        with self.assertRaisesRegex(ValueError, "statistics_days_value"):
            verify_hsa.verify_resources_xml(upstream, missing_plurals)

        mutated_attr = upstream.replace('comment="Deck label"', 'comment="Changed"')
        with self.assertRaisesRegex(ValueError, "deck"):
            verify_hsa.verify_resources_xml(upstream, mutated_attr)

    def test_hoshidicts_patch_guard_rejects_non_english_patch_targets(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            patches = root / "patches"
            patches.mkdir()
            (patches / "english-lookup.patch").write_text(
                (ROOT / "patches/english-lookup.patch").read_text(encoding="utf8"),
                encoding="utf8",
            )
            (patches / "lookup-dispatch.patch").write_text(
                (ROOT / "patches/lookup-dispatch.patch").read_text(encoding="utf8"),
                encoding="utf8",
            )
            (patches / "hoshidicts-english.patch").write_text(
                "diff --git a/src/language/ja/deinflector.cpp b/src/language/ja/deinflector.cpp\n"
                "--- a/src/language/ja/deinflector.cpp\n"
                "+++ /dev/null\n",
                encoding="utf8",
            )
            with self.assertRaisesRegex(ValueError, "non-English"):
                verify_hsa.verify_hoshidicts_patches(root)

            # Valid hoshidicts-english.patch, but english-lookup.patch touches src/lookup.cpp.
            (patches / "hoshidicts-english.patch").write_text(
                (ROOT / "patches/hoshidicts-english.patch").read_text(encoding="utf8"),
                encoding="utf8",
            )
            (patches / "english-lookup.patch").write_text(
                "diff --git a/src/lookup.cpp b/src/lookup.cpp\n"
                "--- a/src/lookup.cpp\n"
                "+++ b/src/lookup.cpp\n",
                encoding="utf8",
            )
            with self.assertRaisesRegex(ValueError, "english-lookup.patch"):
                verify_hsa.verify_hoshidicts_patches(root)

            # Valid english-lookup.patch, but lookup-dispatch.patch deletes an existing line.
            (patches / "english-lookup.patch").write_text(
                (ROOT / "patches/english-lookup.patch").read_text(encoding="utf8"),
                encoding="utf8",
            )
            (patches / "lookup-dispatch.patch").write_text(
                (ROOT / "patches/lookup-dispatch.patch").read_text(encoding="utf8")
                + "-  return results;\n",
                encoding="utf8",
            )
            with self.assertRaisesRegex(ValueError, "purely additive"):
                verify_hsa.verify_hoshidicts_patches(root)
