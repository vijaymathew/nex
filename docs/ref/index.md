# Nex Reference

This reference documents the interpreter-level built-ins currently defined in `src/nex/interpreter.clj`.

The `nex` command itself is documented in the [command reference](../cmd/README.md).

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
- [Concurrency Guide](../definition-of-nex/concurrency.html)

## Conventions

- Method names are listed exactly as implemented.
- Signatures are shown in Nex-style pseudocode.
- `nil` means no useful return value.
- Some `Process` and platform-specific behavior under `lib/` depends on the host operating system.
