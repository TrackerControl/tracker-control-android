import unittest

from normalise_crowdin import chinese_description, company_counts


class CrowdinExportTest(unittest.TestCase):
    def test_company_counts_only(self):
        other = '        <item quantity="other">%d A &amp; B</item>'
        many = other.replace("other", "many")
        counts = "".join(
            f'<plurals name="{name}">\n{other}\n    </plurals>\n'
            for name in ("n_companies_found_week", "n_companies_found")
        )
        unrelated = f'<plurals name="unrelated">\n{other}\n    </plurals>'
        xml = f"<resources>{counts}{unrelated}</resources>"
        expected = xml.replace(other, many + "\n" + other, 2)
        self.assertEqual(company_counts(xml), expected)
        self.assertEqual(company_counts(expected), expected)
        translated = expected.replace("A &amp; B", "C", 1)
        self.assertEqual(company_counts(translated), translated)
        with self.assertRaises(ValueError):
            company_counts(xml.replace(counts, ""))

    def test_repeated_vpn_text(self):
        paragraph = "不需要 root 权限。没有使用外部 VPN 服务器。<i>DNS cloaking</i>。"
        copy = paragraph.replace("。没有", "。 没有")
        clean = f"本地分析。\n\n{paragraph}\n\n开源。\n"
        for count in (0, 1, 5):
            export = clean.replace("本地分析。", "本地分析。 " + copy * count)
            self.assertEqual(chinese_description(export), clean)
        self.assertEqual(chinese_description(copy), copy)
        # Ambiguous edits should stop publication instead of deleting new text.
        with self.assertRaises(ValueError):
            chinese_description(f"本地分析。{copy}补充说明。\n\n{paragraph}")
