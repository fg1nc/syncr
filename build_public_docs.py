"""Cloudflare Pages • Syncr

Build from repository root with Python 3.11 or 3.12:
    python -m pip install mkdocs-material==9.6.14 && python build_public_docs.py
Output directory: public-docs
Production branch: main. Disable branch previews for private work.
Attach docs.getsyncr.io in Pages before adding the Gandi CNAME.
Only the guides below are public, including their text and examples.
"""

import json
import re
import subprocess
import sys
from markdown.extensions.toc import slugify
from pathlib import Path
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parent
SOURCE = ROOT / "docs"
SECTIONS = {
    "Get started": {
        "First sync": "GETTING-STARTED.md",
        "Storage providers": "PROVIDER-QUICKSTART.md"
    },
    "Connect devices": {
        "Peer connections": "P2P-CLI.md",
        "Sharing": "SHARING.md"
    },
    "Protect files": {
        "Conflicts": "CONFLICTS.md",
        "Bulk changes": "BULK-REVIEW.md",
        "Restore by date": "SNAPSHOT-RESTORE.md",
        "Recovery": "RECOVERY.md"
    }
}
GUIDES = {page for pages in SECTIONS.values() for page in pages.values()}
INTRO = """# Syncr documentation

Sync a folder through encrypted storage or connect two devices directly. Start with test files and keep a separate backup during the preview.

[Sync my first folder](GETTING-STARTED.md){ .md-button .md-button--primary }
[Syncr ↗](https://getsyncr.io/){ .md-button }
"""


def public_link(match):
    label, target = match.groups()
    if target.startswith("#"):
        return f"[{label}](#{slugify(target[1:], '-')})"
    path = target.split("#")[0]
    if path in GUIDES or target.startswith(("https:", "http:", "mailto:")):
        return match.group()
    # Keep references to unpublished repository files as plain text.
    return label


def build():
    with TemporaryDirectory() as temp:
        docs = Path(temp) / "docs"
        docs.mkdir()
        home = INTRO
        nav = [{"Overview": "index.md"}]
        for section, pages in SECTIONS.items():
            nav.append({section: [{title: page} for title, page in pages.items()]})
            home += f"\n## {section}\n\n"
            for title, page in pages.items():
                source = SOURCE / page
                if source.is_symlink() or source.resolve().parent != SOURCE.resolve():
                    raise ValueError(page)
                body = source.read_text(encoding="utf-8")
                body = re.sub(r"^\[Guide de Legio\].*?\n\n", "", body)
                body = re.sub(r"\[([^\]\n]+)\]\(([^)\n]+)\)", public_link, body)
                (docs / page).write_text(body, encoding="utf-8")
                home += f"- [{title}]({page})\n"
        (docs / "index.md").write_text(home, encoding="utf-8")
        config = {
            "site_name": "Syncr · Documentation",
            "site_url": "https://docs.getsyncr.io/",
            "site_dir": str(ROOT / "public-docs"),
            "nav": nav,
            "validation": {"links": {"anchors": "warn"}},
            "theme": {
                "name": "material", "language": "en", "font": False,
                "features": ["content.code.copy", "navigation.top", "navigation.expand"],
                "palette": [
                    {"scheme": scheme, "primary": "teal", "accent": "light green",
                     "toggle": {"icon": icon, "name": label}}
                    for scheme, icon, label in [
                        ("slate", "material/weather-sunny", "Light mode"),
                        ("default", "material/weather-night", "Dark mode"),
                    ]
                ],
            },
            "plugins": [{"search": {"lang": "en"}}],
            "markdown_extensions": ["attr_list", "tables", "pymdownx.highlight",
                                    "pymdownx.superfences", "pymdownx.inlinehilite",
                                    {"toc": {"permalink": True}}],
        }
        path = Path(temp) / "mkdocs.yml"
        path.write_text(json.dumps(config), encoding="utf-8")
        subprocess.run([sys.executable, "-m", "mkdocs", "build", "--strict", "-f", str(path)], check=True)


if __name__ == "__main__":
    build()
