# Formatting

```text
nex format FILE
nex format DIR
```

Fixes the indentation of a Nex source file, in place. Given a folder, it
formats every `.nex` file in it and in the folders under it, in name order.

Each line is indented by its depth in the program, two spaces a level:

```text
$ cat app.nex
class Counter
feature
      count: Integer
      increment
  do
count := count + 1
        end
end
$ nex format app.nex
Formatted: /home/ann/app.nex
$ cat app.nex
class Counter
feature
  count: Integer
  increment
  do
    count := count + 1
  end
end
```

Only the indentation of each line changes. Spacing within a line, line
breaks, blank lines and comments stay as they are. A `#!` line is kept. A
file is written only if it changes.

Before writing, the formatter parses the result and compares it with the
original. If they would mean different programs, the file is left as it is
and an error is reported. That can only happen through a bug in the
formatter.

## Output

Each file formatted is reported as `Formatted: PATH`. For a folder, each is
also announced as `Formatting: PATH` first.

## Exit status

- 0: every file was formatted.
- 1: a file does not parse, or a missing argument or path. For a folder,
  formatting stops at the first file that does not parse; the files
  before it are already formatted.
