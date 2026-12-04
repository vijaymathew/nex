# Evaluating a Snippet

```text
nex eval CODE
```

Runs `CODE`, a Nex program given on the command line, as
[`nex FILE`](run.md) would run it from a file. Quote it for the shell:

```text
$ nex eval 'print(1 + 2)'
3
$ nex eval 'across [1, 2, 3] as x do print(x * x) end'
1
4
9
```

Only the first argument is run. `nex eval` takes no options: to run on
the interpreter, or with contracts off, put the code in a file and use
`nex FILE --interpret` or `nex FILE --skip-contracts`.

## Exit status

- 0: the code ran to its end.
- 1: a syntax error, a type error, or an exception the code did not rescue.
