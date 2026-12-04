# Nex Reference

This reference documents the interpreter-level built-ins currently defined in `src/nex/interpreter.clj`.

The `nex` command itself is documented in the [command reference](../cmd/README.md).

## Publishing

The pages at `vijaymathew.github.io/nex/docs/ref` (this reference) and
`vijaymathew.github.io/nex/docs/cmd` (the [command reference](../cmd/README.md))
are generated from these Markdown files. Edit the Markdown, never the HTML,
then regenerate the pages into a checkout of the site:

```text
python3 scripts/build-docs.py ../vijaymathew.github.io/nex/docs
```

The argument is the site's `nex/docs` folder. The script writes `ref/` and
`cmd/` there: one page per Markdown file, the search index (`search.json`) and
the search box's script (`ref.js`). It needs the Python packages `markdown` and
`beautifulsoup4`. Review the result with `git diff` in the site's checkout
before committing it there.

- `index.md` becomes the reference's `index.html`; this README is not
  published. Keep the two Contents lists the same: the sidebar and the
  previous/next links follow the order of the list in `index.md`. In
  `docs/cmd`, which has no `index.md`, the README is the index page.
- The first `# ` heading of a file is its page title.
- Link to other pages and headings as GitHub expects (`data.md#datamutex`);
  the script points them at the generated pages. A link to a file elsewhere in
  the repository becomes a link to it on GitHub.
- Pages in the site folder that no Markdown file produces are left alone and
  listed when the script runs.

## Contents

- [Built-in Functions](functions.md)
- [Foundational Classes](foundational-classes.md)
- [Scalar Types](scalar-types.md)
- [Collection Types](collection-types.md)
- [Cursor Types](cursor-types.md)
- [System Classes](system-classes.md)
- [Exception Classes](exceptions.md)
- [Library Index](libraries.md)
- [Data Libraries](data.md)
- [Audio Libraries](audio.md)
- [Graphics Libraries](graphics.md)
- [IO Libraries](io.md)
- [Math Libraries](math.md)
- [Text Libraries](text.md)
- [Time Libraries](time.md)
- [Networking Libraries](networking.md)

## Conventions

- Method names are listed exactly as implemented.
- Signatures are shown in Nex-style pseudocode.
- `nil` means no useful return value.
