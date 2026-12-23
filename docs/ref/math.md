# Math Libraries

This page documents the math libraries shipped under `lib/math`: [`math/Random`](#mathrandom) and [`math/Big_Integer`](#mathbig_integer). These are library classes, not core built-in classes. Load them with `intern`.

## `math/Random`

`Random` makes pseudo-random numbers. Made with a seed, it gives the same numbers, in the same order, on every run, so a simulation, a game or a training run can be repeated exactly. It is shipped as a Nex library under `lib/math/random.nex`, built on Java's `SplittableRandom`. It is not meant for cryptography.

### Loading

```nex
intern math/Random
```

### Support

| Target | Supported |
|---|---|
| JVM REPL / interpreter | Yes |
| Generated JVM code | Yes |

### Construction

```nex
let repeatable: Random := create Random.with_seed(42)   -- same numbers every run
let different: Random := create Random.make             -- different numbers every run
```

Any `Integer` is a valid seed. Two generators made with the same seed give the same sequence, on both backends.

### Methods

| Method | Arguments | Returns | Description |
|---|---|---|---|
| `make` | none | `Random` | A generator that starts somewhere different on every run. |
| `with_seed` | `seed: Integer` | `Random` | A generator that gives the same numbers on every run with the same seed. |
| `uniform` | none | `Real` | A `Real` from `0.0` up to, but not including, `1.0`, every value equally likely. |
| `below` | `n: Integer` | `Integer` | A whole number from `0` to `n - 1`, each equally likely. Requires `n > 0`. |
| `between` | `low: Integer, high: Integer` | `Integer` | A whole number from `low` to `high`, both included, each equally likely. Requires `low <= high`. |
| `gaussian` | none | `Real` | A number from the standard normal distribution (the bell curve): mean 0, standard deviation 1. For mean `m` and spread `s`, use `m + s * gaussian()`. |
| `noise` | `t: Real` | `Real` | Perlin noise at time `t`: a number from `-1.0` to `1.0` that changes smoothly as `t` changes. The same generator always gives the same value for the same `t`. Requires `t` to be finite. See [Noise](#noise). |

### Noise

`noise(t)` is one-dimensional Perlin noise. Where `uniform` jumps to an unrelated number on every call, `noise` drifts: values at nearby `t` are close, and values far apart are unrelated. That suits anything that should wander rather than jitter, such as a creature's heading, a gust of wind or the height of a skyline.

- It is `0.0` at every whole number and changes direction about once per unit, so step `t` in fractions: `t * 0.05` gives a slow drift, `t * 0.5` a busy one.
- To get a range other than `-1.0..1.0`, scale it: `0.5 + 0.5 * noise(t)` is from `0.0` to `1.0`, and `m + s * noise(t)` wanders around `m`.
- It does not take numbers from the generator, so calling `noise` does not change what `uniform`, `below`, `between` and `gaussian` return. A generator with the same seed gives the same noise on every run, and a different seed gives a different curve.

```nex
let random: Random := create Random.with_seed(7)
from
  let frame: Integer := 0
until
  frame = 6
do
  let x: Real := 200.0 + 100.0 * random.noise(frame.to_real * 0.1)
  print(x.format(1))     -- 200.0, 205.5, 215.5, 229.1, 242.2, 250.8
  frame := frame + 1
end
```

### Functions

`math/Random` also brings in one generic function. (Nex methods cannot be generic, so it takes the generator as an argument.)

| Function | Arguments | Returns | Description |
|---|---|---|---|
| `shuffle` | `items: Array[T], random: Random` | none | Put the elements of `items` in a random order, in place, every order equally likely (the Fisher–Yates shuffle). |

### Example

```nex
intern math/Random

let random: Random := create Random.with_seed(42)
print(random.between(1, 6))               -- a die roll: 1 with this seed
print(random.uniform() < 0.25)            -- true a quarter of the time
let height: Real := 170.0 + 8.0 * random.gaussian()

let cards: Array[String] := ["A", "K", "Q", "J"]
shuffle(cards, random)
print(cards)                              -- ["K", "J", "Q", "A"] with this seed
```

For a quick random number without a generator, `n.pick` on an `Integer` gives a whole number from `0` to `n - 1`, but it cannot be seeded.

## `math/Big_Integer`

`Big_Integer` holds a whole number of any size. An `Integer` has 64 bits and raises `Arithmetic_Overflow` past them; a `Big_Integer` grows as it needs to, for code that computes with large numbers, such as factorials, exact fractions or cryptography exercises. It is shipped as a Nex library under `lib/math/big_integer.nex`, built on Java's `java.math.BigInteger`. A `Big_Integer` never changes: each operation gives a new one.

A contract doesn't need it. Arithmetic in a `require`, `ensure`, `invariant`, `variant` or `assert` already works on exact numbers (see "Arithmetic in contracts" in the syntax guide), so `a + b <= Integer.MAX` means what it says with plain `Integer`s.

### Loading

```nex
intern math/Big_Integer
```

### Support

| Target | Supported |
|---|---|
| JVM REPL / interpreter | Yes |
| Generated JVM code | Yes |

### Construction

```nex
let a := create Big_Integer.from_integer(42)
let b := create Big_Integer.from_string("-123456789012345678901234567890")
```

`from_string` takes decimal digits, after an optional `-`, and nothing else: no `+`, spaces or `_`. `is_integer_text(s)` tells whether a string qualifies. `from_java` takes a `java.math.BigInteger` that a call inside `with "java"` returned.

### Constants

`Big_Integer.ZERO`, `Big_Integer.ONE`, `Big_Integer.TWO` and `Big_Integer.TEN` are 0, 1, 2 and 10, each made once for the whole run. A `Big_Integer` never changes, so they can be shared freely:

```nex
let f := Big_Integer.ONE
across 1 |..| 30 as i do
  f := f * create Big_Integer.from_integer(i)
end
```

`=` compares values, so `Big_Integer.ONE = create Big_Integer.from_integer(1)` is true. `==` asks for the same object, so `Big_Integer.ONE == create Big_Integer.from_integer(1)` is false.

### Operators

`+`, `-`, `*`, `/`, `%` and `^` are the features `plus`, `minus`, `times`, `quotient`, `remainder` and `power`. `<`, `<=`, `>` and `>=` come from `Comparable`, and `=` compares values. Both operands must be `Big_Integer`s, except the exponent of `^`, which is an `Integer`:

```nex
let one := create Big_Integer.from_integer(1)
print(a + one)       -- 43
print(a + Big_Integer.ONE)  -- 43
print(a + 1)         -- type error: `plus` takes a Big_Integer
print(a ^ 3)         -- 74088
```

`/` and `%` round toward zero, as `Integer`'s do, so `-7 / 2` is `-3` and `-7 % 2` is `-1`.

Most features have a contract, so a mistake in using one shows where it is made. `nex verify` follows a `Big_Integer` as the number it is, with each feature as what it computes, and each precondition as an obligation of the routine that calls the feature (see [Big integers](../cmd/verify.md#big-integers)). `nex check` calls the routines that use one. It tests the class itself only with `--allow-effects`, since its features run Java code.

### Methods

| Method | Arguments | Returns | Description |
|---|---|---|---|
| `from_integer` | `n: Integer` | `Big_Integer` | `n` as a `Big_Integer`. |
| `from_string` | `s: String` | `Big_Integer` | The number `s` writes in decimal digits, after an optional `-`. Requires `is_integer_text(s)`. |
| `from_java` | `raw: Any` | `Big_Integer` | The `java.math.BigInteger` `raw`. Requires `is_java_big_integer(raw)`. |
| `plus` (`+`) | `other: Big_Integer` | `Big_Integer` | This number plus `other`. |
| `minus` (`-`) | `other: Big_Integer` | `Big_Integer` | This number minus `other`. |
| `times` (`*`) | `other: Big_Integer` | `Big_Integer` | This number times `other`. |
| `quotient` (`/`) | `other: Big_Integer` | `Big_Integer` | This number divided by `other`, rounded toward zero. Requires `other` not to be zero. |
| `remainder` (`%`) | `other: Big_Integer` | `Big_Integer` | What is left after dividing by `other`, with this number's sign. Requires `other` not to be zero. |
| `power` (`^`) | `n: Integer` | `Big_Integer` | This number to the power `n`. Requires `n >= 0`, and a result of at most a million bits, as a power in a contract may have: for a number of `bit_length` B, `n` up to 1000000 / B. `0`, `1` and `-1` may have any `n` up to 2147483647. |
| `negated` | none | `Big_Integer` | This number with the other sign. |
| `abs` | none | `Big_Integer` | This number without its sign. |
| `sign` | none | `Integer` | `-1`, `0` or `1`, as this number is negative, zero or positive. |
| `bit_length` | none | `Integer` | How many bits this number has, without its sign: `0` for 0, `3` for 5 and -5. |
| `is_zero` | none | `Boolean` | Whether this number is 0. |
| `gcd` | `other: Big_Integer` | `Big_Integer` | The greatest common divisor: the largest number that divides both, and 0 when both are 0. |
| `fits_integer` | none | `Boolean` | Whether this number is from `Integer.MIN` to `Integer.MAX`. |
| `to_integer` | none | `Integer` | This number as an `Integer`. Requires `fits_integer`. |
| `to_real` | none | `Real` | The `Real` nearest this number, infinite when it is too large for one. |
| `to_string` | none | `String` | This number in decimal digits, after a `-` when it is negative. `print` shows the same. |
| `to_java` | none | `Any` | The `java.math.BigInteger` this number is, for use inside `with "java"`. |
| `compare` | `other: Any` | `Integer` | `-1`, `0` or `1`, as this number is less than, equal to or greater than `other`. Raises unless `other` is a `Big_Integer`. |
| `equals` | `other: Any` | `Boolean` | Whether `other` is a `Big_Integer` of the same value. |
| `hash` | none | `Integer` | Equal numbers have equal hashes, so a `Big_Integer` can be a `Set` element or a `Map` key. |

### Functions

| Function | Arguments | Returns | Description |
|---|---|---|---|
| `is_integer_text` | `s: String` | `Boolean` | Whether `s` is decimal digits after an optional `-`, as `from_string` requires. |
| `is_java_big_integer` | `raw: Any` | `Boolean` | Whether `raw` is a `java.math.BigInteger`, as `from_java` requires. |

### Example

```nex
intern math/Big_Integer

let f := create Big_Integer.from_integer(1)
across 1 |..| 30 as i do
  f := f * create Big_Integer.from_integer(i)
end
print(f)                     -- 265252859812191058636308480000000
print(f.fits_integer)        -- false

let two := create Big_Integer.from_integer(2)
let big := two ^ 100
print(big)                   -- 1267650600228229401496703205376
print(big % create Big_Integer.from_integer(1000007))   -- 698635
print(big > f)               -- false

let parsed := create Big_Integer.from_string("-42")
print(parsed.abs.to_integer + 1)                       -- 43
```
