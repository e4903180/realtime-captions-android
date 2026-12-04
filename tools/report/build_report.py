#!/usr/bin/env python3
"""Build the shareable report pages from the Markdown in docs/.

Outputs (in --out):
  report.html          full report (overview, architecture, latency, tests) as one page
  report-page.html     the same page without <!doctype>/<html>/<head> (for a hosted page that adds its own)
  user-guide.html      user guide with screenshots
  install-android.html Android install guide
Every image is embedded, so each HTML file stands alone. Turn them into PDFs with
tools/report/to_pdf.js (Chromium via Playwright).

Usage: python3 tools/report/build_report.py --out build/report
Needs: pip install markdown
"""
import argparse
import base64
import datetime
import html
import pathlib
import re

import markdown
from markdown.extensions.toc import slugify_unicode

ROOT = pathlib.Path(__file__).resolve().parents[2]
DOCS = ROOT / "docs"
REPO_URL = "https://github.com/e4903180/realtime-captions-android"

CHAPTERS = [
    ("report.md", "overview", "專案總覽"),
    ("architecture.md", "architecture", "整體架構"),
    ("latency-analysis.md", "latency", "延遲的架構與分析評價"),
    ("test-results.md", "tests", "測試結果總覽"),
]

CSS = r"""
:root {
  /* Layout: one reading column; chapters stacked, contents as chips at the top. */
  --bg: #fbfbfa; --surface: #ffffff; --fg: #1d2430; --muted: #5b6676; --line: #dfe3e8;
  --accent: #b7791f; --accent-soft: #fdf4e3; --ink: #1f4f82; --pending: #8a94a3; --confirmed: #c98a12;
  --font-body: "Noto Sans TC", "PingFang TC", "Microsoft JhengHei", "WenQuanYi Zen Hei", sans-serif;
  --font-display: "Noto Serif TC", "Songti TC", "PMingLiU", serif;
  --font-mono: "IBM Plex Mono", "SFMono-Regular", Menlo, Consolas, monospace;
}
@media (prefers-color-scheme: dark) { :root:not([data-theme="light"]) {
  --bg: #12161c; --surface: #1a2029; --fg: #e6e9ee; --muted: #a3adbb; --line: #2c3440;
  --accent: #e0a63a; --accent-soft: #2a2216; --ink: #8cb8e8; --pending: #7d8796; --confirmed: #f0b83c; color-scheme: dark } }
:root[data-theme="dark"] {
  --bg: #12161c; --surface: #1a2029; --fg: #e6e9ee; --muted: #a3adbb; --line: #2c3440;
  --accent: #e0a63a; --accent-soft: #2a2216; --ink: #8cb8e8; --pending: #7d8796; --confirmed: #f0b83c; color-scheme: dark }
body { background: var(--bg); color: var(--fg); font-family: var(--font-body); font-size: 16px; line-height: 1.75; }
.wrap { max-width: 880px; margin: 0 auto; padding-block: 32px 64px;
  padding-left: max(16px, env(safe-area-inset-left, 0px)); padding-right: max(16px, env(safe-area-inset-right, 0px)); }
header.cover { display: grid; gap: 14px; padding-block: 12px 28px; border-bottom: 1px solid var(--line); }
.eyebrow { font-size: 13px; letter-spacing: .12em; color: var(--muted); }
h1, h2, h3 { font-family: var(--font-display); line-height: 1.3; text-wrap: balance; color: var(--fg); }
header.cover h1 { font-size: clamp(30px, 6vw, 44px); margin: 0; }
.caption-demo { font-size: clamp(18px, 3.6vw, 24px); font-weight: 700; background: var(--surface); border: 1px solid var(--line);
  border-radius: 10px; padding: 12px 16px; display: flex; gap: 10px; align-items: baseline; flex-wrap: wrap; }
.caption-demo .who { font-family: var(--font-mono); font-size: 14px; color: var(--surface); background: var(--ink); border-radius: 4px; padding: 1px 7px; }
.caption-demo .ok { color: var(--confirmed); } .caption-demo .wait { color: var(--pending); }
.meta { color: var(--muted); font-size: 14px; }
nav.toc { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 4px; }
nav.toc a { font-size: 14px; text-decoration: none; color: var(--ink); border: 1px solid var(--line); border-radius: 999px; padding: 4px 12px; background: var(--surface); }
nav.toc a:hover, nav.toc a:focus-visible { border-color: var(--ink); outline: none; }
section.chapter { padding-top: 28px; }
section.chapter > h1 { font-size: 30px; margin: 24px 0 8px; padding-top: 12px; border-top: 3px solid var(--accent); }
section.chapter > h1 .num { font-family: var(--font-mono); font-size: 15px; color: var(--accent); display: block; letter-spacing: .08em; }
h2 { font-size: 22px; margin: 36px 0 10px; } h3 { font-size: 18px; margin: 26px 0 8px; }
p, li { max-width: 68ch; } a { color: var(--ink); }
strong { color: var(--fg); }
code { font-family: var(--font-mono); font-size: .88em; background: var(--accent-soft); padding: 1px 5px; border-radius: 4px; }
pre { background: var(--surface); border: 1px solid var(--line); border-radius: 8px; padding: 14px; overflow-x: auto; line-height: 1.5; }
pre code { background: none; padding: 0; font-size: 13px; }
.table { overflow-x: auto; margin: 14px 0; border: 1px solid var(--line); border-radius: 8px; background: var(--surface); }
table { border-collapse: collapse; width: 100%; font-size: 14px; line-height: 1.55; font-variant-numeric: tabular-nums; }
th, td { text-align: left; padding: 8px 10px; border-bottom: 1px solid var(--line); vertical-align: top; }
th { font-weight: 700; color: var(--muted); font-size: 13px; background: var(--accent-soft); }
tr:last-child td { border-bottom: none; }
figure { margin: 18px 0; } figure img { display: block; width: 100%; height: auto; background: #ffffff; border: 1px solid var(--line); border-radius: 8px; }
figure.shot img { width: auto; max-width: min(100%, 300px); margin: 0 auto; background: transparent; }
figcaption { font-size: 13px; color: var(--muted); text-align: center; margin-top: 6px; }
blockquote { margin: 14px 0; padding: 8px 14px; border-left: 3px solid var(--accent); background: var(--accent-soft); border-radius: 0 6px 6px 0; }
blockquote p { margin: 4px 0; }
footer { margin-top: 48px; padding-top: 16px; border-top: 1px solid var(--line); color: var(--muted); font-size: 13px; }
@media print {
  :root { --bg: #ffffff; --surface: #ffffff; }
  body { font-size: 11pt; }
  .wrap { max-width: none; padding: 0; }
  section.chapter { break-before: page; padding-top: 0; }
  section.chapter:first-of-type { break-before: auto; }
  footer { break-before: avoid; }
  section.chapter > h1 { margin-top: 0; }
  figure, tr, pre, blockquote { break-inside: avoid; }
  h2, h3 { break-after: avoid; }
  nav.toc a { border: none; padding: 0 8px 0 0; }
}
"""

FONTS = ('<link rel="preconnect" href="https://fonts.googleapis.com">'
         '<link rel="stylesheet" href="https://fonts.googleapis.com/css2?family=IBM+Plex+Mono:wght@500'
         '&family=Noto+Sans+TC:wght@400;700&family=Noto+Serif+TC:wght@700&display=swap">')


def data_uri(path: pathlib.Path) -> str:
    mime = {".svg": "image/svg+xml", ".png": "image/png", ".jpg": "image/jpeg"}[path.suffix.lower()]
    return f"data:{mime};base64," + base64.b64encode(path.read_bytes()).decode()


def link_target(href: str, chapters: dict) -> str:
    if re.match(r"^[a-z]+:|^#", href):
        return href
    name = href.split("#")[0]
    if name in chapters:
        return "#" + chapters[name]
    rel = (DOCS / name).resolve().relative_to(ROOT)
    kind = "tree" if (ROOT / rel).is_dir() else "blob"
    return f"{REPO_URL}/{kind}/main/{rel.as_posix()}"


def render(md_file: str, chapters: dict) -> tuple[str, str]:
    text = (DOCS / md_file).read_text(encoding="utf-8")
    title = re.search(r"^# (.+)$", text, re.M).group(1).strip()
    text = re.sub(r"^# .+\n", "", text, count=1, flags=re.M)
    body = markdown.markdown(text, extensions=["tables", "fenced_code", "sane_lists", "toc"],
                             extension_configs={"toc": {"slugify": slugify_unicode}})

    def img(m):
        attrs = m.group(0)
        src = re.search(r'src="([^"]+)"', attrs).group(1)
        alt_m = re.search(r'alt="([^"]*)"', attrs)
        alt = alt_m.group(1) if alt_m else ""
        path = (DOCS / src).resolve()
        cls = ' class="shot"' if path.suffix == ".png" else ""
        cap = f"<figcaption>{alt}</figcaption>" if alt and path.suffix == ".svg" else ""
        return f'<figure{cls}><img src="{data_uri(path)}" alt="{html.escape(alt)}" loading="lazy">{cap}</figure>'

    body = re.sub(r"<p>\s*(<img [^>]+>)\s*</p>", lambda m: m.group(1), body)
    body = re.sub(r"<img [^>]+>", img, body)
    body = re.sub(r'href="([^"]+)"', lambda m: f'href="{link_target(html.unescape(m.group(1)), chapters)}"', body)
    body = body.replace("<table>", '<div class="table"><table>').replace("</table>", "</table></div>")
    return title, body


def page(title: str, description: str, head_line: str, sections: list, toc: list, standalone: bool) -> str:
    today = datetime.date.today().isoformat()
    nav = "".join(f'<a href="#{i}">{html.escape(t)}</a>' for i, t in toc)
    head = (f"<title>{html.escape(title)}</title>\n"
            '<meta name="claude:viewport-fit-sides" content="cover">\n'
            f'<meta name="description" content="{html.escape(description)}">\n{FONTS}\n<style>{CSS}</style>\n')
    content = (f'<div class="wrap"><header class="cover"><div class="eyebrow">{head_line}</div>'
               f"<h1>{html.escape(title)}</h1>"
               '<div class="caption-demo" aria-label="字幕示意"><span class="who">A</span>'
               '<span><span class="ok">已確定的字是黃色，</span><span class="wait">還在聽的字是灰色</span></span></div>'
               f'<div class="meta">{html.escape(description)}　更新：{today}</div>'
               f'{"<nav class=toc>" + nav + "</nav>" if len(toc) > 1 else ""}</header>'
               + "".join(sections)
               + f'<footer>原始文件與程式：<a href="{REPO_URL}">{REPO_URL}</a></footer></div>')
    if standalone:
        return ('<!doctype html><html lang="zh-Hant"><head><meta charset="utf-8">'
                '<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">'
                f"{head}</head><body>{content}</body></html>")
    return head + content


def build(out: pathlib.Path):
    out.mkdir(parents=True, exist_ok=True)
    chapters = {f: cid for f, cid, _ in CHAPTERS}
    sections, toc = [], []
    for n, (f, cid, short) in enumerate(CHAPTERS, 1):
        title, body = render(f, chapters)
        title = short if n == 1 else title
        sections.append(f'<section class="chapter" id="{cid}"><h1><span class="num">第 {n} 部分</span>{html.escape(title)}</h1>{body}</section>')
        toc.append((cid, short))
    desc = "Android、iPhone／iPad、電腦版即時字幕：架構、延遲分析、測試結果與目前進度。"
    for name, standalone in (("report.html", True), ("report-page.html", False)):
        (out / name).write_text(page("即時字幕專案報告", desc, "REALTIME CAPTIONS · 專案報告", sections, toc, standalone), encoding="utf-8")

    for f, name, title, d in (
        ("user-guide.md", "user-guide.html", "即時字幕使用說明", "開始使用、看字幕、說話者、看電視模式、引擎與設定，附 Android 截圖。"),
        ("install-android.md", "install-android.html", "即時字幕 Android 安裝說明", "下載 APK、安裝、第一次使用與常見問題。"),
    ):
        _, body = render(f, chapters)
        sec = f'<section class="single">{body}</section>'
        (out / name).write_text(page(title, d, "REALTIME CAPTIONS", [sec], [], True), encoding="utf-8")

    # Full introduction (docs/introduction.md): one long page with its own contents list.
    title, body = render("introduction.md", {})
    body = re.sub(r"<h2 id=\"目錄\">目錄</h2>\s*<ol>.*?</ol>", "", body, count=1, flags=re.S)
    toc = re.findall(r'<h2 id="([^"]+)">([^<]+)</h2>', body)
    toc = [(i, re.sub(r"^\d+\.\s*", "", t)) for i, t in toc]
    d = "使用說明、系統架構與技術、模型選擇、延遲報告、資料集來源、台灣腔優化，數字皆附實測出處。"
    sec = f'<section class="single">{body}</section>'
    for name, standalone in (("introduction.html", True), ("introduction-page.html", False)):
        (out / name).write_text(page(title, d, "REALTIME CAPTIONS · 專案完整介紹", [sec], toc, standalone), encoding="utf-8")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="build/report")
    build(pathlib.Path(ap.parse_args().out))
