#!/usr/bin/env python3
"""Render the Nex references (docs/ref and docs/cmd) as HTML pages for the website.

    python3 scripts/build-docs.py TARGET

TARGET is the website's docs folder, e.g. ../vijaymathew.github.io/nex/docs.
The library reference is written to TARGET/ref and the command reference to
TARGET/cmd. Each folder gets one page per Markdown file, a search.json for
its search box, and ref.js, the search box's script. The pages link the site's
stylesheet and scripts as ../../site.css and so on, so TARGET must be the
site's nex/docs folder for them to look right.

The Markdown is the source: a page written here replaces the one in TARGET.
Pages in TARGET that no Markdown file produces are left alone and listed.

Needs the Python packages markdown and beautifulsoup4.
"""

import argparse
import html
import json
import os
import re
import sys
from pathlib import Path

try:
    import markdown
    from bs4 import BeautifulSoup, NavigableString
except ImportError as e:
    sys.exit(f"build-docs: {e.name} is missing; install it with: pip install markdown beautifulsoup4")

REPO = Path(__file__).resolve().parent.parent
GITHUB = "https://github.com/vijaymathew/nex/blob/main/"

# Each reference: its source folder, output folder name, and wording.
SECTIONS = [
    {"src": "docs/ref", "out": "ref", "name": "Nex Reference",
     "eyebrow": "// reference", "search": "Search the reference…"},
    {"src": "docs/cmd", "out": "cmd", "name": "Nex Command Reference",
     "eyebrow": "// commands", "search": "Search the commands…"},
]
SOURCE_DIRS = {s["src"]: s["out"] for s in SECTIONS}

PAGE = """<!DOCTYPE html>
<html lang="en" data-theme="light">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>{title}</title>
<link rel="preconnect" href="https://fonts.googleapis.com">
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link href="https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700&amp;family=JetBrains+Mono:wght@400;500;700&amp;display=swap" rel="stylesheet">
<link rel="stylesheet" href="../../site.css">
<script src="../../site.js"></script>
<link rel="icon" type="image/svg+xml" href="../../assets/icons/nex.svg">
<link rel="icon" type="image/png" sizes="32x32" href="../../assets/icons/nex-32.png">
<link rel="apple-touch-icon" href="../../assets/icons/nex-180.png">
</head>
<body>
<nav class="nav">
<div class="wrap">
<a class="brand" href="../../../nex.html"><img src="../../assets/logo/nex-logo-concept-7-orbit-n-light.svg" data-light="../../assets/logo/nex-logo-concept-7-orbit-n-light.svg" data-dark="../../assets/logo/nex-logo-concept-7-orbit-n-dark.svg" alt="">nex</a>
<div class="nav-links">
<a href="../../tutorial.html">Tutorial</a>
<a href="../../syntax.html">Syntax</a>
<a href="../../../nex.html#learn">Learn</a>
<a href="../../../nex.html#install">Install</a>
<a class="gh" href="https://github.com/vijaymathew/nex" target="_blank" rel="noopener">GitHub ↗</a>
</div>
<button class="toggle" id="theme" aria-label="Toggle dark mode" title="Toggle theme">🌙</button>
</div>
</nav>
<div class="wrap">
<header class="page-head">
<span class="eyebrow">{eyebrow}</span>
<h1>{h1}</h1>
</header>
<div class="doc">
<aside class="side">
<div class="ref-search">
<input type="search" id="ref-q" placeholder="{search}" aria-label="{search_label}" autocomplete="off">
<div class="ref-results" id="ref-results"></div>
</div>
<details class="toc" open>
<summary>{name}</summary>
<ul>{sidebar}</ul>
</details>
{page_toc}</aside>
<main>
<div class="prose">
{prose}
</div>
<div class="next-cards">{cards}</div>
</main>
</div>
</div>
<footer>
<div class="wrap">
<span class="mono">nex</span>
<a href="https://github.com/vijaymathew/nex">GitHub</a>
<a href="../../tutorial.html">Tutorial</a>
<a href="../../syntax.html">Syntax</a>
<span class="r">by <a href="../../../index.html">Vijay Mathew</a></span>
</div>
</footer>
<script src="ref.js"></script>
</body>
</html>
"""

REF_JS = r"""/* Search box for the Nex reference: queries search.json (next to this file). */
(function () {
  var input = document.getElementById('ref-q'), box = document.getElementById('ref-results');
  if (!input || !box) return;
  var index = null, loading = null;

  function load() {
    if (index) return Promise.resolve(index);
    if (!loading) loading = fetch('search.json').then(function (r) { return r.json(); })
      .then(function (d) { index = d; return d; }).catch(function () { index = []; return index; });
    return loading;
  }
  function esc(s) { return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;'); }
  function mark(text, words) {
    var out = esc(text);
    words.forEach(function (w) {
      out = out.replace(new RegExp('(' + w.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + ')', 'ig'), '<mark>$1</mark>');
    });
    return out;
  }
  function snippet(text, words) {
    var low = text.toLowerCase(), at = -1;
    words.forEach(function (w) { var i = low.indexOf(w); if (i >= 0 && (at < 0 || i < at)) at = i; });
    var from = Math.max(0, at - 40), s = text.slice(from, from + 110).replace(/\s+/g, ' ');
    return (from > 0 ? '… ' : '') + s + (from + 110 < text.length ? ' …' : '');
  }
  function run() {
    var words = input.value.toLowerCase().split(/\s+/).filter(function (w) { return w.length > 1; });
    if (!words.length) { box.classList.remove('on'); return; }
    load().then(function (d) {
      var hits = d.filter(function (e) {
        var hay = ((e.title || '') + ' ' + (e.section || '') + ' ' + (e.text || '')).toLowerCase();
        return words.every(function (w) { return hay.indexOf(w) >= 0; });
      }).slice(0, 8);
      box.innerHTML = hits.length ? hits.map(function (e) {
        var head = (e.section || e.title || e.href).replace(/<[^>]*>/g, '');
        return '<a href="' + esc(e.href) + '"><b>' + mark(head, words) + '</b><span>' + mark(snippet(e.text || '', words), words) + '</span></a>';
      }).join('') : '<p>No matches.</p>';
      box.classList.add('on');
    });
  }
  input.addEventListener('input', run);
  input.addEventListener('focus', run);
  input.addEventListener('keydown', function (e) { if (e.key === 'Escape') { box.classList.remove('on'); input.blur(); } });
  document.addEventListener('click', function (e) { if (!e.target.closest('.ref-search')) box.classList.remove('on'); });
})();
"""


def out_name(md_name):
    """The HTML file a Markdown file becomes."""
    return "index.html" if md_name in ("README.md", "index.md") else md_name[:-3] + ".html"


def pages_of(src_dir):
    """The Markdown files of a reference, by output name. index.md wins over README.md."""
    files = sorted(p for p in src_dir.glob("*.md"))
    names = {p.name for p in files}
    return [p for p in files if not (p.name == "README.md" and "index.md" in names)]


# ---------------------------------------------------------------- Markdown

FENCE = re.compile(r"^\s*(```|~~~)")
LIST_ITEM = re.compile(r"^(\s*)([-*+]|\d+[.)])\s+")


def gfm_lists(text):
    """Python-Markdown needs a blank line before a list that follows a paragraph; GitHub does not."""
    out, in_fence, prev = [], False, ""
    for line in text.split("\n"):
        if FENCE.match(line):
            in_fence = not in_fence
        elif (not in_fence and LIST_ITEM.match(line) and prev.strip()
              and not LIST_ITEM.match(prev) and not prev.startswith((" ", "\t", "|", ">"))):
            out.append("")
        out.append(line)
        prev = "" if in_fence and not FENCE.match(line) else line
    return "\n".join(out)


def render_markdown(text):
    return markdown.markdown(gfm_lists(text), extensions=["fenced_code", "tables"])


# ---------------------------------------------------------------- anchors

def slug(text):
    """Pandoc's identifier rule, which the site's existing anchors follow."""
    s = text.lower()
    s = re.sub(r"[^\w\s.-]", "", s)
    s = re.sub(r"\s+", "-", s.strip())
    s = re.sub(r"^[^a-z]+", "", s)
    return s or "section"


def github_slug(text):
    """GitHub's anchor rule, which links in the Markdown are written to."""
    s = re.sub(r"[^\w\- ]", "", text.strip().lower())
    return s.replace(" ", "-")


def short_name(text):
    """'time/Date_Time' -> 'datetime', 'Channel[T]' -> 'channel': a prefix for repeated subheadings."""
    last = text.split("/")[-1]
    last = re.sub(r"\[.*?\]|\(.*?\)", "", last)
    return re.sub(r"[^a-z0-9]", "", last.lower()) or "section"


def assign_ids(headings):
    """Give each (level, text, parent_text) heading an id.

    A subheading takes its section's name as a prefix (time.html#duration-loading) when the
    section documents a library class (its heading is a path such as time/Duration), or when
    the same subheading appears more than once on the page."""
    bases = [slug(t) for _, t, _ in headings]
    counts = {}
    for b in bases:
        counts[b] = counts.get(b, 0) + 1
    ids, used = [], {}
    for (level, text, parent), base in zip(headings, bases):
        if level > 2 and parent and ("/" in parent or counts[base] > 1):
            base = short_name(parent) + "-" + base
        n = used.get(base, 0)
        used[base] = n + 1
        ids.append(base if n == 0 else f"{base}-{n}")
    return ids


# ---------------------------------------------------------------- links

def rewrite_href(href, src_file):
    """Point a Markdown link at the page it becomes, or at the file on GitHub."""
    if re.match(r"^[a-z]+:|^#|^/", href):
        return href
    path, _, frag = href.partition("#")
    frag = "#" + frag if frag else ""
    if not path.endswith(".md"):
        return href  # a site path such as ../definition-of-nex/concurrency.html
    target = (src_file.parent / path).resolve()
    rel = target.relative_to(REPO).as_posix() if target.is_relative_to(REPO) else None
    folder = rel.rsplit("/", 1)[0] if rel and "/" in rel else ""
    if folder in SOURCE_DIRS:
        here = SOURCE_DIRS[src_file.parent.relative_to(REPO).as_posix()]
        there = SOURCE_DIRS[folder]
        name = out_name(target.name)
        return (name if here == there else f"../{there}/{name}") + frag
    if rel is None:
        return href
    return GITHUB + rel + frag


# ---------------------------------------------------------------- pages

def build_page(src_file, title_fallback):
    soup = BeautifulSoup(render_markdown(src_file.read_text(encoding="utf-8")), "html.parser")
    gh_slugs, gh_used = [], {}
    for h in soup.find_all(["h1", "h2", "h3", "h4", "h5", "h6"]):
        g = github_slug(h.get_text())
        n = gh_used.get(g, 0)
        gh_used[g] = n + 1
        gh_slugs.append((h, g if n == 0 else f"{g}-{n}"))

    h1 = soup.find("h1")
    if h1:
        h1_html = h1.decode_contents()
        h1.decompose()
    else:
        h1_html = html.escape(title_fallback)
    h1_text = BeautifulSoup(h1_html, "html.parser").get_text()

    for a in soup.find_all("a", href=True):
        a["href"] = rewrite_href(a["href"], src_file)
    for pre in soup.find_all("pre"):
        code = pre.find("code")
        lang = next((c[9:] for c in (code.get("class") or []) if c.startswith("language-")), None) if code else None
        if lang:
            pre["class"] = [lang]
    for table in soup.find_all("table"):
        table["class"] = ["caption-top", "table"]
        for i, tr in enumerate(table.find_all("tr")):
            tr["class"] = ["header"] if tr.parent.name == "thead" else ["odd" if i % 2 else "even"]

    # Ids for h2..h4, then wrap each heading and what follows it in a <section>.
    heads = soup.find_all(["h2", "h3", "h4"])
    info, parent = [], None
    for h in heads:
        level = int(h.name[1])
        if level == 2:
            parent = h.get_text()
        info.append((level, h.get_text(), parent if level > 2 else None))
    ids = assign_ids(info)
    anchors = {g: ids[heads.index(h)] for h, g in gh_slugs if h in heads}

    root = BeautifulSoup("", "html.parser")
    stack = [(1, root)]
    for node in list(soup.contents):
        node = node.extract()
        if getattr(node, "name", None) in ("h2", "h3", "h4"):
            level = int(node.name[1])
            hid = ids[heads.index(node)]
            while stack[-1][0] >= level:
                stack.pop()
            sec = root.new_tag("section", attrs={"id": hid, "class": f"level{level}"})
            node["class"] = ["anchored"]
            node["data-anchor-id"] = hid
            sec.append(node)
            stack[-1][1].append(sec)
            stack.append((level, sec))
        elif isinstance(node, NavigableString) and not node.strip():
            stack[-1][1].append(NavigableString("\n"))
        else:
            stack[-1][1].append(node)

    toc = []
    for (level, _, _), hid, h in zip(info, ids, heads):
        if level <= 3:
            toc.append((level, hid, h.decode_contents()))

    return {"h1_html": h1_html, "h1_text": h1_text, "root": root, "toc": toc, "anchors": anchors}


def page_toc_html(toc):
    if not toc:
        return ""
    out, open_sub = ["<details class=\"toc\" open>\n<summary>On this page</summary>\n<ul>\n"], False
    for i, (level, hid, inner) in enumerate(toc):
        if level == 2:
            if open_sub:
                out.append("</ul></li>\n")
                open_sub = False
            nxt = toc[i + 1][0] if i + 1 < len(toc) else 2
            if nxt == 3:
                out.append(f'<li><a href="#{hid}">{inner}</a>\n<ul>\n')
                open_sub = True
            else:
                out.append(f'<li><a href="#{hid}">{inner}</a></li>\n')
        else:
            out.append(f'<li><a href="#{hid}">{inner}</a></li>\n')
    if open_sub:
        out.append("</ul></li>\n")
    out.append("</ul>\n</details>\n")
    return "".join(out)


def search_entries(href, page):
    """One entry for the page's opening text, and one per section, as ref.js expects."""
    title = page["h1_text"]
    crumbs = [title]

    def own_text(container):
        parts = []
        for child in container.children:
            if getattr(child, "name", None) == "section":
                continue
            t = child.get_text("\n") if hasattr(child, "get_text") else str(child)
            parts.append(t)
        return re.sub(r"\n{2,}", "\n", "\n".join(parts)).strip()

    entries = [{"objectID": href, "href": href, "title": title, "section": "",
                "text": own_text(page["root"]), "crumbs": crumbs}]
    for sec in page["root"].find_all("section"):
        h = sec.find(re.compile("^h[2-4]$"))
        link = f"{href}#{sec['id']}"
        entries.append({"objectID": link, "href": link, "title": title,
                        "section": h.get_text().strip(), "text": own_text(sec), "crumbs": crumbs})
    return entries


def contents_order(index_file, files):
    """The pages in the order the index's Contents list gives them; any others follow, by name."""
    order, seen = [], set()
    for m in re.finditer(r"\]\(([^)#]+\.md)\)", index_file.read_text(encoding="utf-8")):
        name = m.group(1)
        if "/" not in name and name not in seen and any(f.name == name for f in files):
            order.append(name)
            seen.add(name)
    rest = sorted(f.name for f in files if f.name not in seen and f != index_file)
    return [index_file.name] + [n for n in order if n != index_file.name] + rest


def collect_section(section):
    src_dir = REPO / section["src"]
    files = pages_of(src_dir)
    index_file = next((f for f in files if out_name(f.name) == "index.html"), None)
    if index_file is None:
        sys.exit(f"build-docs: {src_dir} has no index.md or README.md")
    by_name = {f.name: f for f in files}
    order = contents_order(index_file, files)
    pages = {n: build_page(by_name[n], section["name"]) for n in order}
    return {"section": section, "index": index_file.name, "order": order, "pages": pages}


LOCAL_HREF = re.compile(r"^(?:\.\./([\w-]+)/)?([\w.-]+\.html)?(?:#(.*))?$")


def fix_anchors(built):
    """Point each link's #fragment, written to GitHub's anchors, at the id the page was given."""
    anchors = {(b["section"]["out"], out_name(n)): p["anchors"]
               for b in built for n, p in b["pages"].items()}
    problems = []
    for b in built:
        here = b["section"]["out"]
        for n, page in b["pages"].items():
            for a in page["root"].find_all("a", href=True):
                m = LOCAL_HREF.match(a["href"])
                if not m or not m.group(3):
                    continue
                key = (m.group(1) or here, m.group(2) or out_name(n))
                if key not in anchors:
                    continue
                frag = m.group(3)
                ids = set(anchors[key].values())
                if frag in anchors[key]:
                    frag = anchors[key][frag]
                elif frag not in ids:
                    problems.append(f"{b['section']['src']}/{n}: no heading for the link {a['href']}")
                    continue
                a["href"] = a["href"].split("#")[0] + "#" + frag
    return problems


def write_section(built, target, quiet=False):
    section, order, pages = built["section"], built["order"], built["pages"]
    out_dir = target / section["out"]

    index_name = built["index"]

    def label(n):
        return "Contents" if n == index_name else pages[n]["h1_text"]

    out_dir.mkdir(parents=True, exist_ok=True)
    search = []
    for i, n in enumerate(order):
        page, href = pages[n], out_name(n)
        on = ' class="on"'
        sidebar = "".join(
            f'<li><a href="{out_name(m)}"{on if m == n else ""}>{html.escape(label(m))}</a></li>'
            for m in order)
        cards = ""
        if i > 0:
            p = order[i - 1]
            cards += f'<a class="next-card" href="{out_name(p)}"><small>← previous</small><b>{html.escape(label(p))}</b></a>'
        if i + 1 < len(order):
            q = order[i + 1]
            cards += f'<a class="next-card" href="{out_name(q)}"><small>next →</small><b>{html.escape(label(q))}</b></a>'
        title = section["name"] if n == index_name and page["h1_text"] == section["name"] \
            else f'{page["h1_text"]} — {section["name"]}'
        text = PAGE.format(
            title=html.escape(title), eyebrow=section["eyebrow"], h1=page["h1_html"],
            search=section["search"], search_label=section["search"].rstrip("…"),
            name=section["name"], sidebar=sidebar, page_toc=page_toc_html(page["toc"]),
            prose=str(page["root"]).strip(), cards=cards)
        (out_dir / href).write_text(text, encoding="utf-8")
        search += search_entries(href, page)

    (out_dir / "search.json").write_text(json.dumps(search, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    (out_dir / "ref.js").write_text(REF_JS, encoding="utf-8")

    written = {out_name(n) for n in order}
    stale = sorted(p.name for p in out_dir.glob("*.html") if p.name not in written)
    if not quiet:
        print(f"{section['src']} -> {out_dir}: {len(order)} pages, {len(search)} search entries")
        for s in stale:
            print(f"  note: {section['out']}/{s} has no Markdown source; left as it is")
    return stale


def main():
    ap = argparse.ArgumentParser(description="Render docs/ref and docs/cmd as the website's HTML pages.")
    ap.add_argument("target", help="the website's docs folder, e.g. ../vijaymathew.github.io/nex/docs")
    args = ap.parse_args()
    target = Path(args.target).expanduser().resolve()
    if not target.is_dir():
        sys.exit(f"build-docs: {target} is not a folder")
    built = [collect_section(s) for s in SECTIONS]
    problems = fix_anchors(built)
    for b in built:
        write_section(b, target)
    for p in problems:
        print("warning: " + p)


if __name__ == "__main__":
    main()
