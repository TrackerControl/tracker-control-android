"""Repair known Crowdin export losses before publishing the translation PR."""

import re
from pathlib import Path
from xml.etree import ElementTree

LOCALES = ("es", "fr", "it-rIT", "pt-rBR", "pt-rPT")
DESCRIPTION = Path("fastlane/metadata/android/zh-CN/full_description.txt")


def company_counts(xml: str) -> str:
    # Crowdin omits 'many' for these locales. The reviewed integer counts
    # use the same wording as 'other'. Prefer any explicit translator choice.
    def complete(match: re.Match) -> str:
        block = match.group()
        items = ElementTree.fromstring(block)
        if items.find("item[@quantity='many']") is not None:
            return block
        other = re.search(r'^[ \t]*<item quantity="other">.*?</item>', block, re.M | re.S)
        if not other:
            raise ValueError(f"Cannot restore 'many' for {items.get('name')}")
        many = other.group().replace('quantity="other"', 'quantity="many"', 1)
        return block[:other.start()] + many + "\n" + block[other.start():]

    # Splice just the affected items to keep Android escapes and XML formatting.
    result = re.sub(
        r'<plurals name="n_companies_found(?:_week)?">.*?</plurals>',
        complete, xml, flags=re.S,
    )
    resources = ElementTree.fromstring(result)
    for key in ("n_companies_found", "n_companies_found_week"):
        if resources.find(f"plurals[@name='{key}']/item[@quantity='many']") is None:
            raise ValueError(f"Missing company count or 'many' form for {key}")
    return result


def chinese_description(text: str) -> str:
    # The upload can append the next paragraph to the VPN paragraph again
    # on every round trip. Only trim copies matching the standalone translation.
    paragraphs = text.split("\n\n")
    for i, paragraph in enumerate(paragraphs):
        if not i or not paragraph.startswith("不需要 root") or "DNS cloaking" not in paragraph:
            continue
        # Crowdin varies whitespace at sentence boundaries.
        words = paragraph.replace("。", "。 ").split()
        copy = r"\s*".join(map(re.escape, words))
        previous = paragraphs[i - 1].rstrip()
        while match := re.search(copy + r"$", previous):
            previous = previous[:match.start()].rstrip()
        paragraphs[i - 1] = previous
    result = "\n\n".join(paragraphs)
    if result.count("DNS cloaking") > 1:
        raise ValueError("Check the repeated DNS cloaking passage in the Chinese description")
    return result


def normalise(root: Path) -> None:
    for locale in LOCALES:
        path = root / f"app/src/main/res/values-{locale}/strings.xml"
        path.write_text(company_counts(path.read_text(encoding="utf-8")), encoding="utf-8")
    path = root / DESCRIPTION
    path.write_text(chinese_description(path.read_text(encoding="utf-8")), encoding="utf-8")


if __name__ == "__main__":
    normalise(Path.cwd())
