# Changelog

## Unreleased

- **`nex verify` proves routines that use `Real`.** A `Real` is followed
  as the double it is, rounding as the runtime does, so nothing is proved
  that holds of real numbers but not of doubles. `round`, `floor`,
  `ceiling` and `truncate` are checked to have an `Integer` value: for
  example `(x / 2.0).round` with no bound on `x` fails, and a run with
  the value Z3 found confirms it. 166 more routines in the examples are
  attempted and 61 more proved in full; the new failures found are real,
  such as `softmax([∞])` giving `NaN`. A question about `Real`s has Z3's
  full work limit even when it is about `String`s or maps too, which
  proves 18 more invariants. Z3 is asked in runs of 40 queries,
  so one slow query no longer loses a whole file's.
- **`Real` preconditions are checked.** The type checker and `nex verify`
  now know what range a `Real` is in and whether it may be `NaN`: inside
  `if x > 0.0 then`, a call requiring `x >= 0.0` is proved, and
  `sqrt_of(0.0 / 0.0)` is rejected at compile time, since `NaN` is never
  `>= 0.0`. A comparison that fails says nothing of a value that may be
  `NaN`, so `not (x < 0.0)` does not prove `x >= 0.0`. 48 more calls in
  the examples are proved.

- **`nex verify` follows values that may be `nil`.** A `?Integer`,
  `?Boolean`, `?String`, `?Char` or `?T` is `nil` or a value of its type,
  read as its value only after a check that it is not `nil`, so
  `x = nil implies result = 0` and `n > 0 implies result = n` can now be
  proved. A field `value: ?V` of a `Box[Integer]` is a `?Integer`. A type
  parameter constrained by `Comparable` can be ordered, with nothing known
  of the order. No result changes in the examples, none of which takes such
  a value as a parameter.

- **`nex verify` follows `match`.** Each clause is a branch, taken where
  the object is of the clause's class and its guard holds; each object is
  of the class it was made of, below the type it is held as. With no
  `else`, that some clause is taken is an obligation, and a run confirms
  one that is not. The combinators of `Result` and `Option`, the
  spreadsheet's evaluator and datalog's helpers are now attempted: 221 more
  routines in the examples, 189 of them with nothing to prove but a
  `match` over a sealed class, which the type checker already makes sure
  of.

- **`nex verify` follows objects of a generic class outside the class.**
  A parameter `b: Box[Integer]`, a `create Box[Integer].make(5)`, and a
  subclass `Int_Box inherit Box[Integer]` are followed, with `value` an
  `Integer`, and a call such as `b.put(7)` is judged by `put`'s contract
  with `T` an `Integer`. What changes the field in `Box`'s own code is
  known to change it in every `Box[...]`. Routines left out because of a
  generic type alone fell from 85 to 4 in the examples.

- **`nex verify` proves routines that take or return functions.** A
  function value is one nothing is known of, and a call of it may change
  what any `fn` literal or function of the program of its type may
  change, rather than anything: a routine that maps an array through the
  function it is given keeps what it knows of the arrays, unless some
  `fn` of that type changes one. `route_cost` in `examples/digital_map`,
  which totals a route with the cost function it is given, is now proved
  in full, and the searches that take one are now attempted.

- **`nex verify` proves generic functions and the routines of generic
  classes**, once for every type: a value of a type parameter is one
  nothing is known of, and an `Array[T]` is followed as an
  `Array[Integer]` is. `=` and `==` on a type parameter are given no
  properties, since `T` may be `Real` and a `NaN` is not equal to itself.
  A call of a generic function is judged by its contract with each type
  parameter the type its arguments give. The stacks in the book are
  among the routines now proved in full.

- **Ghost code.** `let ghost x := e`, in a routine's body, declares a
  variable that exists only for proofs, such as where the largest element
  so far was found (`examples/proofs/largest_at.nex`). What declares,
  assigns or reads one is ghost code: a run never runs it, on both
  backends and in the REPL, and an invariant clause or assertion that
  reads one is not checked when the program runs. The type checker keeps
  ghost values out of the program. `nex verify` proves ghost code as it
  proves a lemma's body, which must end, raise nothing and change nothing,
  and says so of a routine that relies on ghost code that is not proved.
  `ghost` is a keyword only between `let` and a name, so a program that
  uses it as a name is unchanged. `nex format` and the Emacs and VS Code
  modes know it.
- **A lemma may have an `across` loop**, and a function with an
  `across lo |..| hi` loop can be pure: an interval and its cursor change
  nothing, and the calls an `across` makes of a built-in cursor raise
  nothing.

- **Lemmas.** `lemma name(params) ... end`, declared at the top level like
  a function with no result, states a fact (its `ensure`) and proves it
  (its body), for `nex verify`. A call of a lemma is a statement: its
  `require` is checked and its `ensure` assumed by the proof that makes
  it, so a fact Z3 cannot see by unfolding definitions, such as
  `2 * sum_to(n) = n * (n + 1)` for every `n`, can be proved by induction
  and used (`examples/proofs/triangle.nex`). A lemma is proved only when
  it also ends, raises nothing and changes nothing; a proof that assumes
  one that is not proved says so. A run never runs a lemma: a call
  evaluates its arguments and nothing else, on both backends and in the
  REPL. `nex check` tests lemmas, checking their contracts where they are
  called. `lemma` is a keyword only before a name and `(`, so a program
  that uses it as a name is unchanged. `nex format` and the Emacs and VS
  Code modes know it.
- **`nex verify` uses functions as definitions.** A pure function with no
  loop, whose recursion is proved to end and whose obligations are all
  proved, is given to Z3 as what it computes, so a proof that calls it
  knows its result for any argument, not only what its postcondition
  says. A loop can now be specified by a recursive function, as in
  `examples/proofs/sums.nex`. The report says which functions a routine
  used so, and why any other it calls was judged by its contract only.
- **`nex verify` uses functions that read arrays as definitions.** A
  function used as a definition may now take arrays of `Integer`,
  `Boolean`, `Char` or `String`; each call uses what the arrays hold where
  it is made, so a definition read before an array changes is not used
  after. A loop over an array can be specified by a recursive function, as
  in `examples/proofs/largest.nex`.
- **An error Z3 reports in a query is never a proof.** Z3 goes on past a
  command it cannot read, and may then answer unsat, which `nex verify`
  read as proved. Such a query is now unknown. No proof in `examples/` or
  `lib/` rested on one.
- **`nex verify` no longer drops what may raise where it cannot follow a
  part.** An operation on `Integer`s with an operand it does not
  translate, as `100 / r.to_real.round`, `abs` of such a value, and
  `char_at` or `substring` with such a position or `String`, gave no
  obligation, so a routine could be reported proved in full though the
  operation was never checked. Each is now an obligation, unknown with
  that part as the reason, unless a run shows it failing. `^` is checked
  too: a negative exponent, which raises, and a result too large, which Z3
  decides only for two numbers written out.
- **Quantifiers: `across S as x all P end` and `some`.** An expression
  that is true when `P` holds for each element of `S`, or for one, where
  `S` is anything `across` goes over. Elements are taken in order, and it
  stops at the first that decides. After `across`, `lo |..| hi` is the
  integers from `lo` to `hi`, in loops and quantifiers alike. `all` and
  `some` are keywords only after `across ... as x`, so programs that use
  them as names still run. Both backends run them, and `nex format` and
  the Emacs and VS Code modes lay them out. `nex verify` proves them as
  Z3's `forall` and `exists`, over arrays, strings, sets and intervals,
  follows an `across` over an interval pass by pass, and proves a call
  whose precondition is a quantifier the caller has checked. In an
  `ensure`, `old` cannot read a quantifier's variable; a heir's parameter
  named like a quantifier's variable in an inherited contract is a type
  error, as one that would capture another name already is.
- **A recursive routine may have a `variant`.** Written after `require`,
  it is an `Integer` that is never negative and smaller at each call from
  the routine to itself, or to a routine that may call it back. Each such
  call is checked when the program runs, on both backends, and raises
  `Variant_Violation` when the variant does not decrease or goes below 0;
  `--skip-contracts` turns the check off. If one routine in a cycle of
  calls has a variant, each must, or it is a type error. `nex verify`
  proves each such call, and reports one a run shows failing ("`steps(-1)`
  breaks it"). `nex format` and the Emacs and VS Code modes lay out the
  new clause.
- **`Map.get`'s error names the right method.** A `get` of a key the map
  does not hold said "check with has_key first"; there is no `has_key`, and
  it now says `contains_key`.
- **`nex verify` proves routines with maps and sets.** A `Map` with
  `Integer`, `Boolean`, `String` or `Char` keys, and values of those
  kinds, arrays of them or objects, and a `Set` of those kinds, are
  followed as arrays are: what each holds, how many, and that two names
  may be one map. A map's `get` must be of a key it holds, and is checked:
  a function whose `get` of a literal map lacks the key is reported
  failed. An `across` over a set gives each of its elements once, in an
  order not known, so `seen` is exactly its elements after the loop.
- **`nex verify` proves constructors and class invariants.** A
  constructor starts on a new object with each field at its default, and
  a call of a parent's constructor runs it. A class's invariant is assumed
  and obliged where Nex checks it: an obligation where a constructor ends,
  where a method ends unless it is only called unqualified, and before
  each qualified call `a.m(...)`; assumed after `create` and after each
  qualified call, where a method starts unless it may run while the
  invariant is broken, and of each object passed in as a parameter, which
  the report notes ("assumes the invariants of `a`, as passed in"). An
  object may be of a class below its declared one, so the invariants of
  the classes below that may run a routine are obliged too. A clause with
  a part `nex verify` does not follow is obliged only where a routine
  ends, and the report notes that it is not checked before calls.
- **`nex verify` works out what each routine may change.** After a call,
  only what the routine called, or anything it calls, may change is
  forgotten: a field of the object it runs on, of an object passed to it,
  or of any object; what the arrays hold; or anything, for a call of a
  function value or one `nex verify` cannot see into. A method's call may
  run any redefinition, or any implementation of a deferred routine, so it
  may change what any of them may. After `a.reset`, `b.balance` is kept
  when `a != b` is known, and every other field of `a` is kept. A loop
  forgets only what its body may change.

- **`nex verify` proves routines with objects.** A method of one of the
  program's own classes is proved, and so is a routine that takes,
  returns or makes such objects. Fields are known as they are assigned and
  read, of `this` and of any other object, and so is `old` of one; `==`,
  `!=`, `= nil` and a class's constants are followed. A method's call is
  judged by its contract, its precondition only where no redefinition may
  run in its place, and a query that changes nothing and is not redefined
  is followed into its body. A call that may change something forgets
  every field. In the examples, 779 routines have something to prove
  instead of 549, and 197 are proved instead of 148.
- **Fixed: `nex verify` assumed a redefined method's own `require` where
  its body starts.** Nex checks there the `require` of each declaration,
  OR-ed, so a redefinition may run where only an ancestor's holds. That is
  what is assumed now.

- **`nex verify` follows conversions.** In routine bodies and contracts:
  an `Integer`'s `to_string`, `to_integer`, `abs`, `min` and `max`; a
  `String`'s `to_string`, `to_integer` and `trim`; a `Char`'s `to_string`
  and `to_integer`; and a `Boolean`'s `to_string`. `abs` of the least
  `Integer` overflows, and is an obligation, as an operator's overflow is.
  `to_integer` of a `String` is known for plain digits, with or without a
  `-`; a string that is no number raises, which is not an obligation,
  since nothing can test a string first. In the examples, 231 routines are
  proved instead of 215, and 399 overflow checks instead of 338; and
  `grouped` in `examples/coding_agent/context.nex` is found to overflow
  for the least `Integer`.
- **Fixed: a run could confirm the wrong one of two calls written alike.**
  In `n.abs.to_string = n.abs.to_string`, the two `n.abs` were one node to
  `nex verify`, so a failure of the first could be taken as the second's.
  They are now told apart by where each is written.

- **`across xs as x after seen` names the elements a loop has finished
  with**, in order, for its invariant: `so_far: seen.all(fn (y: Integer):
  Boolean => y <= largest)`. `seen` is an `Array` of what the loop goes
  over, empty when it starts, and gains `x` each time the body finishes
  with it. It works with anything `across` does, can be named only in the
  invariant, and is not built with `--skip-contracts`. `after` is a
  keyword only there, so a variable called `after` still works.
- **`nex verify` follows `across` over an array or a `String`.** When the
  body changes no array, the element is the one at the cursor's position,
  the loop ends at the collection's end, and `after`'s `seen` is what came
  before. So the proposal's `largest`, with `so_far: none_above(seen,
  result)`, is proved, and so is `result = xs.length` for a loop that
  counts.

- **`nex verify` proves code with `all`, `any` and pure functions.** `all`
  and `any` of an array or a `String`, given a `fn` written in place, are
  followed for every element, and what can raise in the `fn` is checked
  for each. A call of a pure function is followed into its body, so a
  postcondition such as `at_least_all: none_above(xs, result)` is proved
  without `none_above` needing a postcondition of its own. An array's
  `slice` is followed too. In the examples, 37 assertions are proved
  instead of 11, and 288 positions instead of 244.
- **Fixed: `nex verify` could prove a postcondition that a `fn` breaks.**
  A variable that a `fn` written in a routine assigns, such as `n` in
  `xs.map(fn (x: Integer): Integer do n := n + 1 result := x end)`, may
  change whenever the `fn` is called; `nex verify` assumed it kept its
  value. Now nowhere in the routine is its value known.
- **A run confirms more of what Z3 finds.** A String that Z3 gives as a
  formula, such as `(str.++ "b" "a")`, is read, and Z3 is first asked for
  short Strings. A position checked in a call that is another call's
  target, as in `xs.slice(a, b).length`, is confirmed at that call.

- **`nex verify` proves code over arrays.** A routine with `Array`
  parameters, locals or result of `Integer`, `Boolean`, `String` or `Char`
  is proved. Its `length`, `is_empty`, `get`, `set`, `add`, `add_at` and
  `remove` are followed, as are the new arrays `[a, b]`, `create
  Array.filled`, `reverse`, `clone`, `take`, `drop`, `concat` and `sort`
  make. Each position given to `get`, `set`, `add_at` or `remove` is
  checked to be within the array, and a run with Z3's array confirms one
  that is not: `min_element([])`. An array is shared, so a change made
  through one name is seen through every other, and two parameters may be
  one array: `aliasing(xs, xs) where xs is [0] breaks it`. A call that may
  change something forgets what every array holds, beyond what its
  `ensure` says; `print`, and a function that changes nothing, do not.
- **`nex verify` proves code over strings and characters.** A String's
  `index_of`, `contains`, `starts_with`, `ends_with`, `substring` and
  `char_at` are followed in a routine's body and in a call's precondition,
  counting characters as Nex does. Each `char_at` and `substring` is
  checked to be within its string, and a run confirms one that is not.
  Routines with `Char` parameters are proved, and `Char`s compare by code.
  The parts of a call are proved without relying on each other, since the
  compiled code and the interpreter run them in a different order. Z3 now
  answers each question afresh, which proves more overall (240 overflow
  checks in the examples instead of 160), and a question about a String's
  features has a smaller limit on Z3's work, since one Z3 cannot answer
  could take over a minute.
- **`nex verify` runs what Z3 finds.** When Z3 finds values that break an
  obligation of a routine, or a call's precondition, the free function it
  is in is run with them, as `nex check --interpret` runs a call; the
  obligation is reported as failed only when the run breaks it at that
  very place, with the call that shows it: `quotient(9223372036854775807,
  1317624576693539401) breaks it`. Otherwise it stays unknown, and the
  reason says what the run did, so a run that breaks nothing points at an
  invariant that says too little. Functions that may reach outside the
  program, and methods, are not run. `nex verify` exits with status 1 when
  an obligation of a routine fails, as for a call.
- **`repeat` and `across` take an invariant**, written before `do` as in
  `from`, and checked the same way: before each pass and after it.
- **`nex verify` proves loops.** Each loop's invariant must hold when it
  starts and after each pass, and its variant must be non-negative and
  decrease; after the loop, the invariant and `until` are what is known of
  what it assigns. A loop without an invariant is still checked, and noted.
  When an invariant says too little, the reason shows the state a pass
  starts in that it allows.

- **Nex gets Z3 for `nex verify`.** The installers download Z3 5.5.0 into
  `~/.nex/z3` (`--no-z3` or `-NoZ3` skips it), and `nex verify` does the
  first time it runs when there is none. The download is checked against a
  checksum Nex holds. `nex verify --install-z3` only downloads it. On
  systems with no build of Z3, such as Alpine Linux, `nex verify` says how
  to get Z3 another way. A Z3 of another version gets a note in the
  report. A Z3 that stopped before reading its input made `nex verify` fail
  with "Stream closed"; it is now treated as a Z3 that could not run.

- **`nex verify` proves routines.** With Z3, the body of each routine whose
  parameters are `Integer`, `Boolean` or `String` is checked against its
  contract for every input its precondition allows: each `ensure` clause,
  each `assert`, and each operation that may overflow or divide by 0. A
  call is judged by its callee's contract. What is not proved says why:
  the values Z3 found that break it, or the part of the code nex verify
  does not follow yet, such as a loop or a feature call. `--strict` counts
  these too.

- **`nex verify` asks Z3 what ranges cannot prove.** When Z3 is found (in
  `NEX_Z3`, `~/.nex/z3/bin`, or on the `PATH`), each call left unknown is
  given to it, with what is known at the call. Z3 relates one variable to
  another, so inside `if a < b then`, a call requiring `low <= high` of
  `span(a, b)` is proved. When Z3 finds values for which a call fails, the
  reason shows them. `--no-z3` turns it off. Without Z3, `nex verify` works
  as before, and says that Z3 was not found.

- **Preconditions on strings are checked.** A `String` local or parameter
  is followed as an `Integer` is: its value when it is one of a few, or
  else its length and the values it cannot be. So inside `if name /= ""
  then`, `nex verify` proves a call requiring `name.length > 0`, and a call
  `greet("")` whose function requires `name /= ""` is now a compile error,
  since it can never succeed. To show such a failure at run time, put the
  value in a variable first. Lengths are counted in characters, as
  `length` counts them. Across the examples, the calls `nex verify` proves
  go from 389 to 573.

- **`nex verify` knows the conditions the code has checked on objects.**
  Inside `if g.has_node(n) then`, a call `g.degree(n)` whose method
  requires `has_node(n)` is proved; so is one requiring
  `m.contains_key(k)` inside `if m.contains_key(k) then`. A method's
  precondition is read on the object it is called on. Such a condition
  holds until something may change: an assignment to a field or a
  top-level variable, a call of a routine that may change something (or
  whose redefinition in an heir may), a command of a built-in collection,
  or a call of a function value. A change later in a loop counts too. When
  a condition no longer holds, the reason names the line and what may have
  changed it. A program that starts tasks keeps no such conditions. Across
  the examples, the calls proved go from 333 to 389. Compiling is
  unchanged.

- **`nex verify` knows the conditions the code has checked.** Inside `if
  is_cell_name(name) then`, after a guard, or in a routine that requires it,
  a call whose precondition is `is_cell_name(name)` is proved, and so is one
  requiring `s.length > 3` inside `if 3 < s.length`. This covers conditions
  that read only numbers, characters, Booleans and strings, through
  operators, their methods, and functions that are pure: ones that read no
  top-level variable, call no routine of a class, extension feature or
  function value, and reach nothing outside the program. When a function is
  not pure, the reason says what makes it so. A condition known to be false
  makes a call of a function fail. A condition stops being known where a
  variable it reads is assigned. Across the examples, the calls proved go
  from 157 to 333. Compiling is unchanged.

- **`nex verify` and the compile-time check on calls know more.** A value
  left out of the middle of a range is known: `if b /= 0 then` proves a call
  that requires `b /= 0`, and a call requiring `n = 0` inside `if n /= 0` is
  rejected. After a guard such as `if n <= 0 then raise "..." end`, the code
  knows `n` is positive. A loop's body knows its `until` condition is false,
  and the code after the loop that it is true. A local or parameter of a
  refinement type, such as `q: Quantity` for `Integer where n: n > 0`, has
  the values its predicate allows; so does a parameter of the callee. For
  `nex verify` only, a `let` or an assignment gives the variable its value,
  so `let size := 10` proves `create Stack.make(size)`. That is never used
  to reject a program, which may still put a bad value in a variable to show
  a precondition failing at run time; `nex verify` reports such a call as
  failed. No example or library file is newly rejected.

- **`nex verify` shows which calls are proved safe (experimental).** It
  reads a file without running it and reports, for each call of a routine
  with a `require`, whether the precondition holds for every value the
  arguments may have there: proved, unknown, or failed. For each clause not
  proved it says why: an argument can be any value there (`whole is count,
  which can be any Integer here`), or the condition uses something it cannot
  follow yet (`items.length`, a `Real`). It knows what the compile-time check
  on calls knows, from `require`, `if`, `when`, `and` and `implies`, for
  `Integer` and `Boolean` arguments. A method call is checked against the
  contract of the class it is called through; it can be proved but is never
  reported as failed, since an override may accept more. `--all` lists the
  proved calls too, and `--strict` makes an unknown call give exit status
  1. See [docs/cmd/verify.md](docs/cmd/verify.md).

- **Assigning to a parameter of a refinement type is checked.** A parameter
  typed as a refinement, such as `q: Quantity`, was checked as the routine
  started but not when the routine assigned it: in a function or a method,
  `q := q - 5` with `q` at 3 went on with -2. It is now checked like an
  assignment to a `let` of that type: a constant that can never satisfy the
  refinement is a type error, and any other value is checked at run time and
  raises `Refinement Quantity violated`. A constructor's parameter was
  already checked.

- **More broken calls are caught at compile time.** The check on a call that
  can never meet its precondition now also uses what the code around it
  guarantees, not only constants. Inside a routine that requires
  `count <= 0`, or in the branch of `if count <= 0`, a call `percent(total,
  count)` against `require whole_positive: whole > 0` reports `This call to
  percent can never meet its precondition 'whole_positive' (whole > 0),
  since whole is count, which is 0 or less here.` What is known comes from a
  routine's `require` and from the conditions of `if`, `elseif` and `when`,
  and the left side of `and` and `implies`, for `Integer` and `Boolean`
  parameters and locals. It stops holding where the variable is assigned,
  in a loop or a block that can be retried that assigns it, and inside a
  closure or `spawn` body. It is never used for a field, or for a variable a
  closure assigns. A method's `require` is used only when the method
  redefines none of an ancestor's, since an override may be entered when an
  ancestor's precondition holds. A `let`'s value is not used, so
  `let d := 0` followed by `percent(10, d)` still runs and fails there. As
  before, only calls of free functions and constructors are checked, and
  nothing is rejected under `--skip-contracts`.

- **A variable shared with a closure is shared wherever it is declared.** When
  a closure or a `spawn` body used a variable that was also assigned, the
  compiled backend shared it only if it was a `let` directly in a routine or a
  `do` block, with a name used nowhere else in the routine. Assigning to a
  parameter inside a closure failed with "Unable to infer expression type
  during lowering", or ran and lost the assignment: `bump()` left `n` as it
  was. So did a `let` in a branch, a loop or another closure, with no error at
  all. Now a parameter or a `let` is shared in every scope, including a
  routine's `ensure` and `rescue` and the functions that read a top-level
  variable, as it always was with `--interpret`. A program that relied on the
  old result prints a different one.

- **A nil check no longer outlives a `retry`.** In `if d /= nil then do ...
  rescue ... retry end end`, the type checker took `d` as not nil throughout
  the block, though the block runs again after its own `d := nil`, and the
  program then failed with "Used a value that is void (nil)". An assignment to
  `d` in a block that can be retried, or in its `rescue`, now ends the nil
  check for the block, as one in a loop's body does. Check `d` inside the
  block instead.

- **Some broken contracts are caught at compile time.** A call that passes
  constants which can never satisfy the callee's precondition is now a type
  error, since it would fail every time it ran: `safe_div(10, 0)` against
  `require nonzero: b /= 0` reports `This call to safe_div can never meet its
  precondition 'nonzero' (b /= 0), since b is 0.` Before, the program ran up
  to the call and failed there. The same goes for a constant given a
  refinement type that it can never satisfy: `let q: Quantity := 0`, an
  assignment to such a variable, or such an argument. This first step checks
  calls of free functions and constructors, not features called on an
  object, since an override may accept more calls. It works out `Integer`,
  `Boolean` and `Char` constants with arithmetic, comparisons, `and`, `or`,
  `implies` and `not`. An assertion it cannot decide is left to the check at
  run time, so a call that could succeed is never rejected. With
  `--skip-contracts` a precondition is not checked at all, so a call that
  breaks one is not rejected either; refinement types are still checked. A
  program that broke a precondition on purpose with constants, to see the
  run-time error, no longer compiles. See "Contracts checked at compile time" in
  `docs/md/SYNTAX.md`.

- **`nex check` makes channels, tasks and atomics.** A routine or creation
  procedure with a parameter of type `Channel[T]`, `Task`, `Task[T]`,
  `Atomic_Integer`, `Atomic_Integer64`, `Atomic_Boolean` or
  `Atomic_Reference[T]` was not called before ("no way to make a
  Channel[String]"), and neither was a routine taking an object made by
  one. A channel is made empty and buffered; a task, finished with a
  generated result; an atomic, holding a generated value. A call that would
  wait for ever on a channel, since no other task runs during a check, is
  dropped at once and counted on its own ("would wait for ever on a
  channel"), not reported as a hang; a `receive(ms)` gives `nil` at once.
  The report also says "an" before a vowel: "no way to make an Animal".

- **A task that fails with nothing awaiting it is reported.** Before, its
  error disappeared: the program carried on and ended with status 0, and a
  task waiting on the failed one looked as if it were waiting on a slow one.
  Now, when the program ends, each such failure is printed after the
  program's output, with its line, as `Error in a task that nothing awaited:
  ...`, and `nex` exits with status 1. A program stopped by Ctrl-C or ended
  by `exit` reports them too (with its own status). `await`, `await_any`,
  `await_all` and a `select` clause on `t.await` all count as awaiting; a
  cancelled task has not failed. A jar from `nex compile jvm` does the same.
  The Definition (Section 6.1) now says what a task's failure is, and that
  it is never lost.

## 0.8.3 - 2026-12-10

- **`Json` rejects an object with the same key twice.** `create Json.make()`
  now raises an error that names where the key is repeated:
  `Json: points[2] has key "x" twice`. Before, the last value was kept
  silently. `create Json.lenient()` keeps that old behaviour, and so does the
  new `json_parse_lenient` primitive; `json_parse` itself is now strict too.
- **Fixed: JSON objects of more than 8 keys lost their key order.** Both
  `json_parse` and `json_stringify` scrambled the keys of such an object into
  hash order. They now keep the order the keys were written in.
- **Fixed: a jar from `nex compile jvm` took 2-3 seconds to start.** Every
  entry in the jar was stamped with the time the jar was written, and
  Clojure uses a namespace's compiled classes only when they are newer than
  its source beside them, so each run compiled `clojure.core` and the other
  libraries shipped with their source again. Entries now keep the time of the
  file they come from, and a jar starts in under a second. From a source
  checkout, the runtime's own namespaces are now compiled ahead of time too
  (in a separate JVM, once per process) rather than put in the jar as source.

## 0.8.2 - 2026-12-09

- **An interned file's top-level `let`s are globals.** Its top-level
  statements run once, before those of the file that interns it, nested
  interns first, however often it is interned. Its functions and the
  interning program can read its `let`s. Before, only the interpreter ran
  these statements; the type checker and the compiler saw only the file's
  classes and functions, so a function that read its own file's `let`
  failed with "Undefined variable" once the file was interned. The
  interpreter now also runs them once rather than at every `intern`. In the
  REPL a module's statements run the first time it is interned in the
  session. `console` and `program` are bound before any of them, so a
  module's top-level code can use them, and a type error in a module's
  top-level statement names the module's file.

- **Fixed: inside a class, a call to one of its own methods could take the
  type of a free function with the same name.** The compiler called the
  method but typed the call by a same-named, same-arity top-level function,
  so with `function query(s: String)` next to a `Db.query(key): Db_Rows`
  method, `query(key).add(entry)` inside `Db` failed with "Unsupported
  target call expression for lowering (target-type \"Void\")". The
  class's own or inherited method now wins, as the type checker and the
  interpreter already had it.

- **Fixed: `nex check --no-shrink` called its example "shortest example
  found".** An example that was not shortened is now reported under
  `example found, not shortened`.

## 0.8.1 - 2026-12-04

- **`nex check FILE` tests a file's classes against their own contracts.**
  It creates objects, calls their public routines in random sequences with
  generated arguments, and reports each way it finds to break a contract,
  shrunk to the shortest example it can find, written as Nex statements. A
  call whose own precondition does not hold is dropped, as the checker's
  mistake. After that point a broken postcondition, invariant, `assert`,
  loop contract, or precondition of a routine called inside is a failure,
  and so are crashes and calls that do not return. An exception a routine
  raises itself is only noted unless `--strict` is given. The program runs
  compiled, as `nex FILE` runs it, or on the interpreter with `--interpret`.
  A `Function` argument is one of a few `fn`s that fit its type. Routines
  that may use files, the network, the clock, threads or Java are not
  called. Failures are saved in `.nex-check/` and tried first next time. The
  exit status is 1 when something fails, and `--seed` repeats a run. Free
  functions are tested too.

- **`Canvas` has `translate`, `rotate`, `scale`, `push` and `pop`.** As in
  Processing, they move, turn and stretch everything drawn after them, text,
  pictures and pen width included, and each works in the coordinates the
  earlier ones made. `push` saves the transformation, pen color, pen radius
  and font, and `pop` brings them back; `push_depth` counts unmatched pushes.
  Distances are in user coordinates and `rotate` takes degrees,
  counterclockwise, like `picture`. Rotated shapes and text, which could not
  be drawn before, now can. `clear`, `color_at` and the mouse position ignore
  the transformation. Drawing without one is unchanged.

- **`Random.noise(t)` gives Perlin noise.** It returns a `Real` from `-1.0`
  to `1.0` that changes smoothly as `t` changes, for wandering motion, wind
  or terrain: `random.noise(time * 0.05)`. A generator gives the same value
  for the same `t` every time, and two generators with the same seed give the
  same noise, on both backends. It is `0.0` at every whole number. Calling it
  does not change what `uniform`, `below`, `between` and `gaussian` return, so
  adding noise to a seeded program leaves its other numbers as they were.

## 0.8.0 - 2026-11-27

- **An `extend` block can be typed into the REPL.** The REPL did not count
  `extend` as opening a block, so it took `extend String` on its own as a
  complete input and reported "unexpected '<EOF>', expected {'[', 'feature',
  'private', 'note'}". Every following line then failed on its own. It now
  keeps reading until the extension's `end`, whether `feature`, generic
  parameters (`extend Array [T -> Comparable]`) or `note` follow on the same
  line or the next. `extend` is a soft keyword, so only its declaration
  position counts: `x.extend(y)` and `let extend := 3` are still complete
  inputs.

- **A built-in type's extension can be called in the REPL with type checking
  off.** After `extend String feature is_palindrome: Boolean ... end`, the
  call `"Level".is_palindrome` failed on the compiled backend with
  "Attempting to call unbound fn:
  #'nex.compiler.jvm.runtime/builtin-method-string-is-palindrome" unless
  `:typecheck on` had been given. Such a call reaches the function that
  implements the feature only through the type checker, which did not run
  while checking was off, the REPL's default. While the session extends a
  built-in type, the REPL now checks each input quietly for these calls, as
  it already did for the parameter types of `fn` literals. Nothing is
  printed and nothing fails because of it. The interpreter was not affected.

- **An extension's type constraint is checked when the receiver is an array
  literal or an inferred local.** With `extend Array [T -> Comparable]
  feature maximum: T ... end`, the call `[create A, create A].maximum`, for
  a class `A` that is not `Comparable`, type-checked and failed only at run
  time, with "Array.sort requires Comparable elements". It is now a
  compile-time error: "'maximum' is a feature of Array [T -> Comparable]
  only, and A does not satisfy Comparable." The check read the receiver's
  type arguments only in the form a declared type such as `let xs: Array[A]`
  has, which was already checked.

## 0.7.9 - 2026-11-25

- **A `spawn` inside a `fn` can use a local from outside the `fn`.**
  `[1, 2].map(fn (k: Integer): Task[Integer] do result := spawn do result
  := x * k end end)`, with `x` a local of the enclosing routine or block,
  failed to compile with "Unable to infer expression type during
  lowering": the spawn's own captures were never passed on to the `fn`
  around it, so the `fn` did not capture `x`. A spawn body is now treated
  exactly as a `fn` literal in the same place.

- **The interpreter evaluates each argument of a function call once.** A
  call to one of the program's own functions went through its Function
  object with the argument expressions rather than their values, so the
  interpreter evaluated every argument twice: `show(c.next)` advanced `c`
  twice and printed its second value. The compiled backend was not
  affected.

- **Fields set by an unqualified call stick when the routine was called on
  a non-variable.** In a routine called on something other than a
  variable, `(create Counter.make).bump_twice` or `a.b.m`, the interpreter
  made the routine's unqualified calls (`bump`) on a copy of the object, so
  every field they assigned was lost and `bump_twice` returned 0. The
  compiled backend was not affected.

- **A lambda in a class invariant can use the object's own features.** An
  invariant such as `no_overlaps: bookings.all(fn (b: Booking): Boolean do
  result := clashes(b.start, b.finish) = 1 end)`, whose lambda calls a
  routine of the class (bare or as `this.clashes`), failed to compile with
  "Unable to infer expression type during lowering". Lambdas in routine
  bodies and in `require`/`ensure` already worked; the invariant's are now
  converted the same way.

- **A deferred routine with no parameters may leave out its parentheses.**
  `area: Real deferred` now declares a deferred routine, as `area: Real do
  ... end` already declared one with a body; before, only `area(): Real
  deferred` parsed. `require` before `deferred` and `ensure ... end` after it
  work the same way. Without parentheses the `deferred` is required, since
  `area: Real` alone is a field.

## 0.7.8 - 2026-11-24

- **Breaking: a union variant with no data has no constructor.** For
  `union Move ... Resign end`, `Resign` is now exactly the class you would
  write by hand, `class Resign inherit Move end`: it has nothing to
  initialise, so it gets no `make`, and is created like any class without
  constructors, with `create Resign` (generic: `create Nothing[Integer]`).
  `create Resign.make` and `create Resign.make()` no longer work; the error
  says what to write instead: "Class Resign has no constructors; create it
  with `create Resign`". Variants with data keep their `make(...)`, and an
  `enum union` member keeps the `make` that records its ordinal (take it
  from its type, `Side.Black`). The hand-written `None` of `data/Option`
  is not a union and still has its `make()`.

- **A `match` with a clause guard can be typed into the REPL.** A guard
  such as `Step(dx, dy) if dx > 1 then ...` was counted as an `if` block
  that needed its own `end`, so the REPL kept asking for more input after
  the `match`'s `end`, and an extra `end` then failed to parse. A guard
  `if` (one that follows a pattern on its line) no longer counts as a
  block.

- **A REPL function whose body uses `fn (x) => ...` is defined.** With
  type checking off (the REPL's default), a function or class whose body
  held a `fn` literal with its parameter types left out, such as
  `scores.filter(fn (s) => s > threshold)`, failed with "Unable to infer
  expression type during lowering", and the function was left undefined.
  Those types are worked out by the type checker, which did not run. It now
  runs quietly for such inputs, to supply them; nothing else about the
  lenient mode changes, and no type error is reported or enforced.

- **A zero-argument function returning `?T`, or with a `require`, works
  in the type-checked REPL.** With `:typecheck on`, `function pick():
  ?String` was rejected as an override of `Function.call0` that "changes
  the return type from Any to ?String", and a zero-argument function with a
  precondition was rejected as strengthening one. The REPL checked a
  function's generated wrapper method as if someone had written it as an
  override. A class that inherits `Function` and overrides `call0` itself
  is still checked.

- **A map or set stored in a collection is shared, not copied, in compiled
  code.** After `xs.add(m)` or `outer.set(k, m)`, a later `m.set(...)` did
  not show in `xs` or `outer` when the program was compiled (the default
  for `nex file.nex`), though it did in the interpreter. The same was true
  of a `Set`, and of a map or set reached through `convert`. So a tree of
  `Map[String, Any]` nodes built with `add` lost whatever was set on each
  new node after it was added. A conversion meant only for the
  interpreter's representation of maps and sets was also copying the
  compiled backend's own.

## 0.7.7 - 2026-11-23

- **`Map_Entry.make` and `Map.from_entries`.** `create
  Map_Entry.make("abc", 123)` builds an entry, with `K` and `V` inferred
  unless written (`create Map_Entry[String, Integer].make(...)`). `create
  Map.from_entries(entries)` builds a `Map` from an `Array[Map_Entry[K,
  V]]`; a repeated key keeps its last value. Together they turn the `Array`
  that a Map's `map` gives back into a `Map`: `create
  Map.from_entries(ages.map(fn (e) => create Map_Entry.make(e.key, e.value
  * 2)))`. A bare `create Map_Entry` is reported as needing `make(key,
  value)`. In the interpreter, `create Map.<anything>(...)` used to
  ignore the constructor and return an empty map. An unknown one is now
  `Constructor not found`.

- **`create` on a built-in type with no constructor is a proper error.**
  `create Task`, `create Byte`, `create Integer16`, `create Integer32`,
  `create Any`, `create Void` and `create Nil` used to pass type checking.
  A file then failed in the compiled backend with "uses a construct the
  compiled backend does not support yet", which pointed at `--interpret`
  as a workaround when there isn't one. The REPL said `Undefined class`
  (or, for `create Any`, quietly made an object). Now each is reported
  with how to get such a value, for example `Cannot create Task; a Task
  comes from spawn`, with or without `:typecheck on`. A program's own
  class with one of these names (`class Task`) is created as before.

- **A recursive type alias is a type error, not a stack overflow.** An
  alias stands for its definition wherever it's used, so one that refers
  back to itself has no finite expansion: `declare type Pair =
  Function(Integer, Pair): ?Pair`, or `A = Array[B]` with `B = Array[A]`.
  Running a file with one crashed with a `StackOverflowError` in the type
  checker. In the REPL, the alias was recorded anyway, and every later line
  overflowed, with or without `:typecheck on`. Now the declaration is
  reported: `Type alias Pair refers to itself (Pair -> Pair)`, followed by
  a hint to declare a class for a recursive type. A REPL line declaring one
  is turned away and the session carries on.

- **A refinement used as a type argument is checked.** With `declare type
  Q = Integer where n: n > 0`, an `Array[Q]`, `Map[String, Q]` or
  `Box[Q]` held values that broke `n > 0`, because only a `let`,
  parameter, return or field typed `Q` itself was checked. A value
  entering such a slot is now checked, and a bad one raises `Refinement Q
  violated`. The checked places are:
  - features that store an element: `Array.add/add_at/set`,
    `Map.put/set` (key and value), `Set.add`, `Channel.send/try_send`,
    `Min_Heap.insert`, `Atomic_Reference.make/store` and the new value of
    `compare_and_set`;
  - the elements of an array, map or set literal, nested ones too
    (`let qs: Array[Array[Q]] := [[1], [0]]`);
  - the result of a `spawn` stored as a `Task[Q]`;
  - an argument of a generic class's routine or constructor whose
    parameter is typed in its type parameters (`create Box[Q].make(v)`,
    `b.set(v)` for `set(v: T)`);
  - a whole collection narrowed into a collection of refinements by a
    `let`, assignment, argument, `result` or field (`let qs: Array[Q] :=
    raw`, where `raw: Array[Integer]`): every element is checked, and an
    `Atomic_Reference`'s current value.

  Features that only look an element up (`contains`, `index_of`,
  `remove`, `get`) are not checked: asking whether a list holds a value
  that could never be in it is just false. A `Channel`, `Task` or
  `Min_Heap` can't be checked as a whole without consuming it, so only
  what enters one is. In the REPL these checks need `:typecheck on`. A
  program with no refinement in a type argument is unaffected: nothing is
  generated or wrapped.
- **An error in a `spawn` body says so.** Its trace read `at line 3, in
  AnonymousSpawn_1.call0`, an internal name; it now reads `at line 3, in a
  spawn body`, as one in a closure reads `in an anonymous function`.
- **Assigning a local declared with a refinement is checked.** `let q: Q
  := 5` was checked, but `q := -1` after it was not, so `q` could hold a
  value `Q` forbids and pass it on to anything that trusts its type
  (`[q]`, `create Box[Q].make(q)`). The assignment itself now raises
  `Refinement Q violated`, for a local or global, `?` or not, in the REPL
  too. A field was already checked on assignment, and `result` is checked
  when the routine returns.
- **Fixed: `convert` to a generic alias applied to arguments was always
  false.** `convert x to y: Pair[String]`, for a refinement `Pair[T]` or a
  plain alias `Box2[T]`, tested against a class named after the alias. It
  now tests what the alias stands for (`Array[String]`) and, for a
  refinement, every predicate, including a refinement built on another
  (`SPair[T] = Pair[T] where ...`). As with `Array[String]` itself, the
  elements' types are not tested at run time.
- **Fixed: a routine returning a `?` alias started `result` at an empty
  collection in compiled code.** `function f(): ?Box2[Integer] do end`,
  with `declare type Box2[T] = Array[T]`, returned `[]` instead of `nil`:
  the compiled backend dropped the `?` when it expanded a generic alias.
- **A `?` refinement is checked.** `let q: ?Q := -1` was accepted: a
  detachable refinement was never checked. `nil` still passes; any other
  value is checked, as are `?Q` elements (`Array[?Q]`).
- **A generic refinement applied to type arguments is checked.** With
  `declare type Pair[T] = Array[T] where a: a.length = 2`, `let p:
  Pair[String] := ["only"]` was accepted: no check was made for a
  refinement written with type arguments, at a `let`, parameter, return or
  field. It is now checked against `Array[String]`.
- **Fixed: a refinement of a refinement was half-checked by the
  interpreter.** With `declare type Small = Q where n: n < 10`, `let s:
  Small := -1` was accepted under `--interpret`: only `Small`'s own
  predicate ran, not `Q`'s. Both backends now check the base's predicate,
  then the refinement's own.
- **Fixed: `convert` to a refinement whose base is an alias was always
  false.** `convert x to y: Small` (base `Q`, a refinement) and `convert x
  to y: Pos` with `declare type Pos = Count where ...` (base `Count`, a
  plain alias) tested the value against a class named after the base, which
  never matched. They now test the base's runtime type and every predicate
  in the chain. A chain of plain aliases (`Num = Count`, `Count = Integer`)
  resolves the same way.
- **Fixed: under `--interpret`, a refinement declared in an interned file
  went unchecked in the main file.** `let q: Quantity := -1` was accepted,
  and `convert x to y: Quantity` was false even for a valid value.
- **Fixed: a `?` alias refused `nil`.** `let m: ?Q := nil`, for any
  `declare type Q = ...` (plain, refinement or generic), failed with
  "Cannot assign Nil to variable 'm' of type ?Q": the `?` was dropped when
  the alias was expanded.
- **Fixed: in the REPL, a generic alias lost its type argument on later
  lines.** After `declare type Pair[T] = ...` and `let ps:
  Array[Pair[String]] := ...`, the next line's `ps.add(["c", "d"])` failed
  with "Argument `value` of `add` should be Array[T], but got
  Array[String]".
- **Fixed: in the REPL, a map or set declared with an alias type could not
  be changed.** After `declare type C = Integer`, `let m: Map[String, C]
  := {"a": 1}` and then `m.put("b", 2)` failed with "Type error: a value
  was not of the expected type". A line naming an alias runs on the
  interpreter, whose maps and sets the compiled lines after it could not
  use. The same went for a `Set`, and for a map inside an array.

## 0.7.6 - 2026-11-19

- **A `let` may not reuse the name of a routine.** A `let` in a class's
  routines was already refused when it reused the name of a field or
  constant. It is now refused for a visible routine too, own or inherited:
  in `let rest := fn(t: T): Stream[T] do result := rest.map(f) end`, `rest`
  is the function being defined, not the stream's `rest`. Parameters, loop
  variables and pattern bindings may still reuse such a name.
- **An unknown feature of a function is an error.** `f.map(3)`, where `f`
  holds a function, was typed `Any`. So the mistake was reported only where
  the value was used ("Cannot assign Any to variable ..."), and when nothing
  used it, compiled code failed on the call itself. It is now reported at
  the call: "`map` is not a feature of `f`, a function of type ... A
  function is called: `f(...)`."

- **Fixed: a closure could not call a function held in a field.** Inside an
  anonymous function or `spawn` body in a method, `g(t)`, where `g` is a
  field of type `Function(...)`, failed in compiled code with "internal
  error in the compiled backend: Unable to infer expression type during
  lowering". The same call directly in the method worked, and so did the
  interpreter. Writing `g.call1(t)` avoided it.
- **Fixed: a closure could not always reach the object of the routine that
  made it.** In a closure made inside a method:
  - `let me := this` before the closure, then `me.get` in it, failed in
    compiled code with "Unable to infer expression type during lowering",
    unless the local was typed (`let me: Box := this`);
  - a routine with no arguments called without parentheses (`get`, or
    `get.to_string`) failed the same way.

  In the interpreter, a closure stored in a field (a stream's
  `delayed_rest`) lost track of its object after its first call, and its
  next call failed with "Undefined method" or "Method not found". A closure
  that outlived its routine could also run its calls on whatever object the
  routine's caller variable held by then.
- **Fixed: a routine called bare as a receiver, with arguments.** `rest.map(f)`,
  where `rest` is a routine with no arguments, was typed `Any`, so
  `result := rest.map(f)` was refused with "Cannot assign Any". Without
  arguments (`rest.v`) it worked. The interpreter then failed on it with
  "Cannot assign to undefined variable: rest".

## 0.7.5 - 2026-11-18

- **A constructor may not use the object before its fields are assigned.**
  A field of a class type is void until the constructor assigns it. These
  programs type-checked, then failed at run time with "Used a value that is
  void (nil)"; each is now a compile-time error that names the field:
  - calling a routine of the object that reads a field not yet assigned,
    directly or through other routines (`this.call_a` before
    `a := create A`);
  - reading such a field, also from a closure made before the assignment;
  - passing `this` to other code before every field is assigned;
  - assigning a field on only some paths (`if c then a := create A end`).
    The check was "assigned somewhere in the constructor"; it is now "on
    every path", as the Definition says;
  - calling a parent constructor that reaches an override reading a field
    the class has not assigned yet. The parent's constructor runs the
    class's overrides, so such a field must be assigned before the call.
    When the parent's constructor reaches no such override, it can still be
    called first, as usual.

  A routine called early that reads no unassigned field is still allowed.
  None of the examples or libraries needed a change.
- **Fixed: the interpreter skipped contracts on delegated calls.** A call
  that runs a routine of a named class on the current object did not check
  the callee's precondition or postcondition: `super.m(...)`, `P.m(...)`, a
  parent constructor `P.k(...)`, a sibling constructor `this.k(...)`, and
  `this.m(...)` during construction. So `super.set(-5)` ran even though
  `set` requires a non-negative argument. Compiled code checked them, as the
  Definition says it should; the interpreter now does too.
- **Fixed: a compiled program could not end with a `let`.** When the last
  statement was a top-level `let` of an `Integer`, `Real` or `Boolean`
  (`let x: Integer := 3`), the program failed with "Used a value that is
  void (nil)". The variable was kept in a JVM local, but the program's result
  was read from the map of top-level values. A `String` was not affected, and
  neither was the interpreter.
- **The examples in `SYNTAX.md` are tested in both backends.** Every
  `nex` block in `docs/md/SYNTAX.md` that type-checks as a file now runs,
  compiled and interpreted, in the test suite. Both runs must give the same
  output without an error, unless the docs show the error on purpose.
  Templates and fragments that do not type-check are skipped. This test found
  the `let` bug above: four of the doc's first examples crashed in compiled
  code.
- **Fixed: `this` in a generic class lost its type parameters.** Inside
  `class Stream[T]`, `this` was typed as a bare `Stream`, which reads every
  parameter as `Any`. So a call through `this` whose argument mentions `T`,
  such as `this.finite(t, d, e)` with `d: Function(T): T`, was refused with
  "should be Function(Any): Any, but got Function(T): T". `this` is now a
  `Stream[T]`.
- **A constructor called by its bare name is now a type error.** In
  `default do make(0) end`, the checker accepted `make(0)` and both backends
  failed at run time ("Undefined method" in the interpreter, a void value in
  compiled code), while the constructor was also reported as leaving its
  fields uninitialized. The error now says to delegate with `this.make(...)`.
  `Claude_Model.from_environment` in `examples/coding_agent` had this bug,
  and now uses `this.make(...)`.
- **A contract view in the Emacs mode.** `C-c C-v` (`nex-contract-view-mode`)
  folds every routine's and function's body to `do …` and hides `rescue`
  clauses, leaving the signatures, `require` and `ensure` clauses, class
  invariants, fields and comments: what a client of the code may rely on.
  The buffer is read-only while the view is on; `C-c C-v` again shows the
  full code. The bodies are found by the same walk that indents the code.
- **Fixed: compiled code could not read a `Char` field from outside its
  class.** A `Char` is stored as a JVM `int`, like an `Integer32`, and a field
  read by reflection (from another class, a top-level `let`, or a copy) was
  taken for an `Integer32`, so `leaf.symbol` or `print(p.ch)` failed with "a
  value was not of the expected type". Each compiled class now records which
  of its fields hold a `Char`. The interpreter was not affected.
- **A class may not be named `Array`, `Map` or `Set`.** These built-in type
  names are identifiers, not keywords like `String` and `Integer`, so
  `class Set[T]` was accepted. Compiled code then read `Set[...]` as the
  built-in collection, and calls on the class's objects failed at run time
  with an unrelated type error. It is now a type error that names the class.
  `extend Array[T]` and the other extensions of built-in types are
  unaffected.
- **Fixed: the interpreter called the wrong object when a routine's own names
  shadowed the caller's variable.** An unqualified call inside a routine is
  routed back through the variable the routine was called on, and that
  variable was looked up in the routine's own scope. So `t.put(1)`, where
  `put` has a parameter `t` and calls another routine of its class, or
  `result.put(1)` inside a function, failed with a void or "method not found"
  error. Compiled code was not affected.
- **Fixed: `nex format` and the Emacs mode indented a deferred routine with
  `deferred` on its signature line wrongly.** With `ensure ... end` after
  `name(...) deferred`, the `end` was taken to close the class, and the rest
  of the class lost a level of indentation.

## 0.7.4 - 2026-11-14

- **Faster `char_at`, `length` and `Char.to_integer` in compiled code.**
  `c.to_integer` on a `Char` is now a single JVM instruction, since compiled
  code already keeps a `Char` as its code point; before, it made a `NexChar`
  and looked the method up at run time. `s.char_at(i)` and `s.length` call
  runtime helpers that take and return primitive values, instead of the
  general built-in method call, which boxed the index and the result. A loop
  that sums the code points of an ASCII string with `char_at` runs about 7x
  faster (90M calls: 1.61 s before, 0.24 s now). Out-of-range indexes raise
  the same `Index_Out_Of_Bounds` error as before.
- **Faster indexing of strings with characters outside the Basic
  Multilingual Plane.** Such a string records the offset of every 32nd
  character, not every 64th, so finding a character takes at most 31 steps
  instead of 63. A 32-character block with no surrogate pair now needs no
  steps at all, and the string remembers the last character it found, so a
  loop over `char_at(i)`, `char_at(i + 1)`, ... takes one step per character.
  The remembered position is safe to share between threads. On a 9,000-
  character string with an emoji in every ninth position, 90M sequential
  `char_at` calls take 1.34 s, down from 5.63 s; in random order they are
  about a quarter faster than before. Plain strings are unchanged.
- **Benchmarks for string indexing.** `char_at` and `char_at_wide` in
  `benchmarks/` time 90M `char_at` calls on an ASCII string and on one with
  an emoji in every ninth position, in Nex, Java, Python and Clojure.

## 0.7.3 - 2026-11-12

- **Strings and Chars are Unicode code points, as the Definition says.** A
  `Char` now holds any code point, `0..1114111`, so an emoji is one `Char`
  (`#😀`, `#128512`, `(128512).to_char`); before, a `Char` was 16 bits and
  could not hold one. String `length`, `char_at`, `substring`, `index_of`,
  `chars`, `across` and the functional methods count characters, not UTF-16
  units: `"😀".length` is `1`, not `2`, and iterating `"a😀b"` gives three
  Chars instead of splitting the emoji into two invalid halves. Plain text
  is stored and indexed exactly as before (constant-time `length` and
  `char_at`); only a string that holds a character outside the Basic
  Multilingual Plane carries an index, which keeps `char_at` fast on it.
  Strings that come from Java, files, the console, HTTP, regex and JSON
  follow the same rule. A `Char` passed to a Java `char` parameter must fit
  in 16 bits; pass `c.to_integer` to an `int` code-point parameter instead.
  `Char.to_upper`/`to_lower` return a `String`, as they always did (the
  reference said `Char`).
- **`to_bytes` raises on text that is not a sequence of characters.** Text
  from the host can hold an unpaired UTF-16 surrogate; `to_bytes` used to
  write it as `?`, so `from_bytes` did not give the text back. It now raises
  `Conversion_Error`, as `from_bytes` does on bytes that are not UTF-8.
- **Limits of the numeric types, and overflow tests.** `Integer.MIN` and
  `Integer.MAX` (also `Integer64.MIN`/`MAX`), `Integer32.MIN`/`MAX`,
  `Integer16.MIN`/`MAX` and `Byte.MIN`/`MAX` name each type's range, as
  values of that type, and `Real.MAX` is the largest finite `Real`. There
  is deliberately no `Real.MIN`; the least finite `Real` is `-Real.MAX`.
  The new queries `a.can_add(b)`, `a.can_subtract(b)` and
  `a.can_multiply(b)` on `Integer` are true exactly when the operator would
  not raise `Arithmetic_Overflow`. On `Byte`, `Integer16` and `Integer32`
  they are true when the `Integer` result fits back in the type. They never
  overflow themselves, so a precondition can say `require a.can_add(b)`
  where `a + b <= Integer.MAX` would raise.
- **Fixed: the interpreter raised on `a - Integer.MIN` for negative `a`.**
  `-1 - Integer.MIN` is `Integer.MAX`, but the interpreter reported an
  overflow. Compiled code was already right.

## 0.7.2 - 2026-11-09

- **Every constructor must call a constructor of each parent that has
  one.** If a parent has constructors, declared or inherited, each
  constructor of the heir must run one of them: `P.make(...)`,
  `super.make(...)`, or through another constructor of the heir that it
  delegates to with `this.k(...)`. A call on the parent that is not a
  constructor (`P.show()`) does not count. A class that declares no
  constructors of its own can inherit them from at most one parent; with two
  or more parents that have constructors, it must declare one that calls a
  constructor of each. Before, a heir only had to call a parent's constructor
  when the parent had a field that needed attaching. Code that skipped a
  parent's constructor now fails to type-check, with an error naming the
  parent and suggesting the call.
- **Only scalars, `Array`, `Map` and `Set` fields start with a value.** A
  scalar field starts at its zero value, and an `Array`, `Map` or `Set` field
  as an empty collection (`[]`, `{}`, `#{}`). Every other non-optional field
  must be assigned by each constructor. Fields typed `Console`, `Task`,
  `Any` or a function type were exempt, so they could be left `nil` and fail
  when first used (compiled, a `Console` field was `nil`; the interpreter
  quietly created one). Assign such a field, or make it optional (`?T`). The
  error now names the class, and points at the constructor.
- **Names that two parents declare separately are ambiguous on the heir.**
  When `class C inherit A, B` gets members with the same name and number of
  arguments from both parents, and they are unrelated (each parent declared
  its own, rather than both inheriting one from a common ancestor), `C` still
  inherits both, and each parent's code keeps using its own. But a bare `x`
  or `this.x` in `C`, `c.x` or `c.m()` on a value of type `C`, `C.K` and
  `create C.make(...)` are rejected as ambiguous, in `C`'s heirs too. Before,
  they silently meant the first parent's. Inside `C` or a heir, write `A.x`
  or `B.x`. A client can use the object as an `A` or a `B`, or `C` can expose
  the one it means through a feature of its own. Declaring the member in `C`
  settles it. Members reached twice from a shared ancestor, two `deferred`
  routines (they join into one), and `private` members are never ambiguous.
- **`once` cannot be put on a constant.** `once k: Integer = 5` used to be
  accepted and meant nothing, since a constant can never be assigned. It is
  now a parse error; `once` is for fields.
- **`spawn` runs tasks on their own threads, not the JVM's shared pool.**
  Compiled `spawn` used the common pool, which has about one thread per core,
  so a few tasks blocked on a channel, `sleep` or IO stalled every other task:
  50 tasks waiting on a channel for a later task to send never finished.
  Tasks now get a virtual thread each on Java 21 and later, and a thread from
  a growing pool on Java 17. 10,000 tasks that each sleep for 200 ms finish in
  about the time of an empty program. A task still running when the program
  ends does not keep it alive, as before.

## 0.7.1 - 2026-11-07

- **Calling a closure is about 12 times faster in compiled code.** When a
  function value's type is a known signature (`let f := fn (x: Integer):
  Integer do ... end`, or a parameter typed `Function(x: Integer): Integer`),
  `f(x)` calls the closure's compiled method directly, its arguments and
  result unboxed. 20 million calls went from about 1.2 s to 0.1 s, as fast as
  Java. A function value of another kind (a function passed by name, a
  closure whose declared types differ from its variable's) is called as
  before.
- **Function values are called without reflection.** A closure, or a class
  inheriting `Function`, with a `call0` to `call3` is called through a fixed
  interface wherever the runtime calls it: `Array.sort`'s comparator,
  `fold`, `map`, `filter` and the rest. `fold` and `map` with a closure are
  about 25% faster.
- **Sorting with a comparator is nearly twice as fast.** On top of the
  above, `a.compare(b)` on two `Integer`s compiles to a JVM instruction.
  Sorting 2 million integers with a comparator went from about 2.6 s to
  1.45 s, close to Java's time.
- **Fix: arithmetic on a value from Java inside `with "java"`.** An operand
  whose type is only known at run time, such as `System.nanoTime() /
  1000000`, stopped the compiler with "Unsupported binary opcode emission".
  `+`, `-`, `*`, `/`, `%`, `^` and unary minus on such a value are now done at
  run time, exactly as the interpreter does them: Integer or Real arithmetic
  by what the values are, with Nex's errors for a zero divisor, and `+`
  concatenating when one side is a string. (0.6.9 fixed this only for Java
  methods whose return type is known.)
- **Benchmarks.** `benchmarks/` has the same twelve programs in Nex, Java,
  Python and Clojure: startup, recursion, an integer loop, sorting, a
  string-keyed map, string concatenation, and function, method, polymorphic
  and closure calls. `python3 benchmarks/run.py` runs them and reports each
  language's time as a multiple of Java's, for the whole run and for the
  work alone. `benchmarks/README.md` has the results.

## 0.7.0 - 2026-11-07

- **Unary minus keeps the type of a signed operand.** `-a` on an `Integer16`
  or `Integer32` is now of the same type, not an `Integer`, and negating the
  minimum raises `Arithmetic_Overflow`, as `abs` does. On a `Byte` it still
  gives an `Integer`. Code that relied on `-a` being an `Integer` needs
  `(-a).to_integer()`.
- **A call binds tighter than a minus before a literal**, as for any operand:
  `-7.abs` is now `-(7.abs)`, which is -7, and `-5i16.abs()` is `-5i16`. Write
  `(-7).abs` for 7. Parentheses also stop a minus from being folded into a
  constant, so `-(-32768i16)` now raises instead of being read as the
  out-of-range constant `32768i16`.
- **The least `Integer` can be written** as `-9223372036854775808`: a literal
  one past its type's maximum is allowed right after a minus.
- `nex format` no longer prints `-(-x)` as `--x`, which starts a comment.

## 0.6.9 - 2026-11-06

- **Open features: `extend`.** A class can be given new features from
  outside its declaration, in another module if need be:

  ```nex
  extend Shape
  feature
    area(): Real
      deferred
      ensure non_negative: result >= 0.0
      end
  end

  extend Circle
  feature
    area: Real do result := 3.14159 * radius * radius end
  end
  ```

  Callers write `s.area` as for any feature, and calls dispatch on the
  object's class. An extension's contracts are inherited by every
  implementation, and the class invariant is checked around extended
  routines. A `deferred` feature must be implemented by every concrete heir
  in the program. A heir with none is a compile error that names the
  extension and its file, so a program combining a module that adds an
  operation with one that adds a class gets told exactly what is missing. A
  default body lets heirs skip it. An extension adds routines only (no
  fields, constructors or invariants), sees only its target's public
  features, and cannot replace a feature the class already has. Two
  extensions cannot add the same feature. See
  `docs/proposals/open-features.md`.
- **Extending built-in types.** `String`, `Integer` and the other numeric
  types, `Char`, `Boolean`, `Array [T]`, `Map [K, V]`, `Set [T]`, `Task`,
  `Channel`, the atomic types, `Console`, `Process` and `Program` can be
  extended: `extend String feature is_palindrome: Boolean do ... end end`
  makes `"Level".is_palindrome` work. In the body, `this` is the value and
  the type's own features can be used without `this.`. A constraint limits
  an extension to some type arguments: `extend Array [T -> Comparable]`
  gives `maximum` to arrays of comparable values only. Extensions of `Any`
  and `Comparable` reach every value, user objects included. A class cannot
  redefine a feature added this way.
- **Extending Java classes and interfaces.** After `import
  java.lang.StringBuilder`, `extend StringBuilder feature ... end` adds
  features to it, and the class's methods can be called in the body
  without `this.`. A subclass, or a class implementing an extended
  interface (`extend List`), has the feature too. A feature may be added to
  only one class of a Java hierarchy, and cannot replace one of the class's
  methods. The Java classes that hold Nex's own values (`ArrayList`,
  `HashMap`, `String`, ...) cannot be extended; the error says which Nex
  type to extend instead.
- **`extend` in the REPL.** An `extend` input adds the features to a class
  an earlier input declared, on both backends. A module the input interns
  may extend classes of the session too.
- **The REPL type-checks inputs that only intern modules.** An input such as
  `intern geometry/Shapes` used to run without checking what the module
  declares. It is now checked with the session, as `nex file.nex` checks a
  file's interns. Interning a large library may take a little longer.
- **Error traces name the right file.** A runtime error in a class or free
  function of an interned module now says which file it is in, `at line 6
  of Geometry.nex, in Circle.check_me`. It used to give only the line, with
  nothing to say it was not in the main file. A routine an extension adds,
  and closures inside either, report the extension's file. A jar run with
  `java -jar` shows the same files in its stack traces.
- **Fix: `convert` to a Java class** (`convert a to b: StringBuilder`) was
  never true, on either backend. It now tests the object as Java does: a
  subclass or an implementing class matches, and a Nex `String` is a
  `java.lang.CharSequence`.
- **Fix: arithmetic on a Java method's result** (`xs.size() * 2`) stopped
  the compiler with "Unsupported binary opcode emission". A Java method
  returning a number, `boolean`, `char` or `String` now gives the matching
  Nex type.
- **Fix: `compare` through a `Comparable`-typed value** failed on a user
  object in compiled code ("Method not found on type: compare").
- **Fix: a missing deferred feature in a class of a path-qualified module**
  (`intern geometry/Triangles`) was reported twice, once under the internal
  name `geometry.Triangle`, whose suggested fix was not valid Nex. It is now
  reported once, naming the class as the source does.
- **Editors.** `nex format`, the Emacs mode and the VS Code extension lay
  out an `extend` block like a class and highlight `extend` and its target.
  `extend` is a soft keyword, so it remains an ordinary name elsewhere
  (`let extend := 3`). The outline lists each `extend` block with its
  features. A class written in the formatter's style, with `feature` flush
  with `class`, is now outlined as one block; its outline entry used to stop
  at the first section.

- **Only `Function` objects can be called like functions.** `f(...)` on an
  object whose class defines `call1` (or another `callN`) but does not
  inherit `Function` is now a type error. It used to be allowed, even though
  such an object was already refused wherever a `Function` value was
  expected. Add `inherit Function` to the class to make it callable.
- **`Char.is_whitespace`** tells whether a character is whitespace: space,
  tab, newline, return, and the other Unicode spaces except the
  non-breaking ones, as Java's `Character.isWhitespace` decides. It works on
  both backends.
- **`nex` starts about a quarter faster.** A release now ships the grammar's
  lexer and parser prebuilt, so a run no longer has the ANTLR tool read and
  analyse `nexlang.g4` first, which took about 0.25 s. An empty program went
  from about 0.8 s to 0.6 s. A source checkout still builds the parser from
  the grammar.
- **Checking and compiling a program is 2 to 5 times faster.** A module a
  program interns is parsed once rather than four times; the walks over a
  program's syntax tree, which the parser, type checker and compiler make
  many of, are about 80 times faster; and the type checker's signatures of
  the built-in types, and the compiler's list of built-in classes, are built
  once instead of for every expression. Checking, compiling and running a
  program that interns four modules went from 1.1 s to 0.23 s, and a small
  one from 0.19 s to 0.08 s (in a JVM already running, so without startup).
- **The REPL answers an input about 4 times faster**, from the same changes:
  about 7 ms for a simple input, from 29 ms.
- **Sorting is much faster in compiled code.** `sort()` compares Integers,
  Reals, Strings and Chars directly, and a comparator is called without
  looking it up again on every comparison. Sorting 2 million integers went
  from about 15 s to 1.7 s, or from 55 s to 2.8 s with a comparator.
- **Integer `/` and `%` are about 8 times faster in compiled code.** They
  were calls into the runtime with both numbers boxed. An integer loop of 50
  million iterations went from about 1.7 s to 0.2 s, as fast as Java. A zero
  divisor and `MIN / -1` raise the same errors as before.
- **String `+` is about 5 times faster in compiled code**, and maps with
  string keys about 3.5 times: a value stored in a collection is no longer
  converted when its type shows it needs none, and `Map.get` looks a key up
  once instead of twice. 500,000 puts and gets with keys built by `+` went
  from about 0.44 s to 0.12 s.

## 0.6.8 - 2026-11-05

- **Faster calls to free functions.** In a compiled program, a call to one
  of the program's own functions is now a direct JVM call, with `Integer`,
  `Real`, `Boolean` and `Char` arguments and results passed unboxed. It used
  to look the function up by name and call it through Java reflection,
  boxing every argument, on every call. A recursive `fib(40)` went from
  about 8 s to 0.5 s, close to plain Java. The REPL still looks functions up
  by name, so a later input can redefine one.
- **Faster `Byte`, `Integer16` and `Integer32` in compiled code.**
  Arithmetic and comparison on them, their literals, conversions between
  them and `Integer` (`to_integer`, `to_byte`, `to_integer16`,
  `to_integer32`), and their `bitwise_and`, `bitwise_or`, `bitwise_xor`,
  `bitwise_not`, `min` and `max` methods are now JVM instructions. So are
  the shift, rotate and bit methods when the count or bit index is a
  constant. Each used to be a call into the runtime with its numbers boxed.
  A literal such as `31i32` is now made once, not each time it is used. A
  count that is not a constant, or is out of range, still goes to the
  runtime and raises the same errors.

  Their values are also now plain JVM numbers in variables, fields and
  routine calls (a `Byte` argument or result stays a shared, cached box):
  the tagged object that keeps a value's type is made only where one goes
  into `Any`, a generic, a collection or a runtime call. In tight loops,
  `Integer32` and `Integer16` code went from about 30x slower than the same
  code on `Integer` to within about 15% of it, and `Byte` code is as fast
  as `Integer` code.
- **Faster `Byte_Array` in compiled code.** `get`, `set` and `length` are
  now JVM array instructions on the underlying `byte[]`, with the index
  checked inline, instead of a call into the runtime with the index boxed.
  Summing a `Byte_Array` element by element went from about 1 s to about
  70 ms for 20 million elements. An index out of range raises the same
  error as before.
- **Fix: comparing a detachable `?Byte`, `?Integer16` or `?Integer32`**
  with `nil` or with a value (`o /= nil`, `o = 7i16`) failed in compiled
  code ("Used a value that is void").

## 0.6.7 - 2026-10-30

- **`nex doc` marks deferred classes.** A deferred class is headed
  `Deferred class: Tool` (or `Sealed deferred class`), with a line saying
  only its heirs can be created, and each routine it leaves deferred is
  marked *(deferred)*. A parent's type arguments are kept too:
  `Inherits from: Tool[Integer]`, not `Tool`.
- **Readable constraint errors.** A type argument that does not satisfy its
  generic constraint is now reported as Nex writes it, `Type argument
  Array[Integer] does not satisfy constraint Comparable`, instead of as the
  type checker's internal data (`{:base-type "Array", :type-args
  ["Integer"]}`).
- **Lambdas in contracts.** A lambda in a `require` or `ensure` clause that
  uses the routine's own arguments, such as
  `require fits: xs.all(fn (w) => w.length <= n)`, now works in compiled
  code; it used to stop the compiler with "Unable to infer expression type
  during lowering". Lambdas in a free function's `rescue` clause are
  covered by the same fix.
- **`nex doc` shows contracts as code.** A lambda in a contract used to
  come out as the parser's internal data (`words(text).all({:generic-params
  nil, :expression-body ...})`), and a generic type as its bare name
  (`Array` for `Array[String]`). Contracts now read as they are written,
  `words(text).all(fn (w) => w.length <= width)`, with parentheses wherever
  the meaning needs them (`(a + b) * c`, which used to lose them), and types
  in full: `Array[String]`, `?Map[String, Integer]`, `Function(Integer):
  String`. Error messages and editor hovers use the same printer, and gain
  the same fixes; every contract in the standard library and the examples
  prints as text that parses back to the same code.
- **A class defined twice** is now a type error, `Class 'Point' is defined
  more than once (at lines 1 and 6)`, instead of a crash in the compiler
  (`Cannot invoke "Object.toString()" because "s" is null`) or, in the
  interpreter, the first definition silently disappearing.

## 0.6.6 - 2026-10-30

- Headers support in http-post.
- Release automation script.
- Coding agent example and tutorial.

## 0.6.5 - 2026-10-29

- **Prebuilt releases for Linux, macOS and Windows.** Each GitHub release
  now carries `nex-<version>.tar.gz` and `nex-<version>.zip`, which need only
  Java 17 or later: unpack, put `bin` on `PATH`, run `nex`. Windows gets its
  own launcher, `bin/nex.cmd`. `scripts/package-release.sh` builds the
  archives, and the new Release workflow tests them on all three systems
  (Java 17 and 25) before attaching them to the release. The command line
  itself is now handled in one place, `nex.cli`, which both launchers start,
  so they behave the same. `install.sh` installs this same folder layout,
  with the shipped libraries inside it rather than copied to `~/.nex/deps`,
  and links `nex` to its launcher. `bootstrap-install.sh` now installs the
  latest prebuilt release (`--version` picks another), checked against the
  release's `SHA256SUMS`, so the one-line install needs only Java;
  `--from-source [--ref REF]` builds from source as before (default
  `main`), and a release without a prebuilt archive is built from source
  automatically. The release archive includes `install.sh`, which installs
  a prebuilt folder as it is, without the Clojure CLI. On Windows,
  `irm https://raw.githubusercontent.com/vijaymathew/nex/main/install.ps1 | iex`
  installs the latest release for the current user (no administrator
  rights), checked against `SHA256SUMS`, adds it to the user `PATH`, offers
  to install Java with `winget` when there is none, and takes `-Version`,
  `-InstallDir`, `-NoModifyPath` and `-Uninstall`. Fixed along the way: a relative
  `--classpath` entry (`--classpath lib.jar`) was looked up in the Nex
  installation folder rather than the folder `nex` was run from;
  `nex doc file.nex out.md` likewise wrote `out.md` into the installation
  folder; and the REPL's `program.working_directory` was the installation
  folder.

- **Debugger: line breakpoints work.** `:break file.nex:17` and
  `:break Class.method:17` never stopped: the interpreter handed the debugger
  a copy of each statement without its line number (only `assert` kept
  one). A file can now be named as written (`text_buffer.nex:17`, or
  `tut/text_buffer.nex:17`), not only by its full path. A line breakpoint
  stops once each time the line runs, and `:next` moves to the next line,
  rather than stopping again at each call on the same line. `:ignore` and
  `:every` counted every hit twice, so `:ignore 1 1` skipped nothing; they
  count each hit once now.

- **Editor support: `nex lsp` and a VS Code extension.** `nex lsp` is a
  language server: in any LSP editor it underlines the syntax and type errors
  `nex <file>` would report while you type (an error inside an interned file
  shows on its `intern` line, linked to where it is), formats the document
  with `nex format`, and gives an outline of classes, constructors, features,
  functions, unions, type aliases and top-level `let`s. Hovering over a name
  shows its type, or the signature, note and `require`/`ensure` of the
  feature, constructor or function it calls (a class shows its note and
  invariant), and go to definition jumps to where it is declared — a
  feature, class or function, in an interned file or the standard library
  too, or a local, parameter or global. Completion offers, after `x.`, the
  features of x's type (worked out even while the line is half-typed and
  does not parse), after `create C.` C's constructors, the classes where a
  type is expected, and elsewhere the locals, parameters, features,
  globals, functions, classes and keywords in scope. The VS Code extension
  in `editor/vscode` runs it and adds a TextMate grammar for highlighting,
  snippets, a Run button and REPL commands (Shift+Enter sends the selection
  to a `nex` REPL in the terminal). nex-mode registers `nex lsp` with eglot,
  so `M-x eglot` (or `eglot-ensure` on `nex-mode-hook`) gives Emacs the same
  errors and formatting.

## 0.6.4 - 2026-10-28

- **`implies`.** `a implies b` is true when `a` is false, and otherwise `b`,
  which then runs only when `a` holds. It binds loosest of all, below `or`,
  so `a and b implies c or d` is `(a and b) implies (c or d)`, and groups to
  the right (`a implies b implies c` is `a implies (b implies c)`), the one
  binary operator that does. Its right side sees the left's narrowings and
  object-test bindings, as an `and`'s does: `x /= nil implies x.valid()`,
  `?x as y implies y.valid()`. `implies` is now a keyword. `nex format`,
  the Emacs mode and the docs-site highlighter know it.

- **`old e` now means `e`'s value on entry, as in Eiffel.** The whole
  expression is evaluated once, after the precondition and before the body,
  so `old count()`, `old box.n` and `old other.balance` (with `other` a
  parameter) report the entry state. Before, only the fields were recorded
  and the expression was evaluated at exit against them, so a query or
  another object's field silently gave its current value. `old` now covers
  the whole call chain after it (`old a.b()` is `old (a.b())`; before, it
  was `(old a).b()`), which also fixes `old twice()` failing with
  `` `` is not a feature of Integer``. Because the precondition runs first, it
  can guard an `old` expression (`require items.length > 0` makes
  `old items.get(0)` safe). An exception raised evaluating `old e` on entry is
  held back, as in Eiffel, and raised (as itself, not as a contract
  violation) only if the postcondition reads `old e`, so
  `old items.length = 0 or items.get(0) = old items.get(0)` holds on an empty
  array. New compile errors: `old` over `result`, nested
  `old`, and `old` over a name the postcondition binds itself.

## 0.6.3 - 2026-10-23

- **`map`, `filter`, `fold`, `reduce`, `any`, `all`, `count` and `find` on
  every built-in collection** (Array, Set, Map, and String over its Chars).
  `xs.map(fn (x) => x * 2)`, `xs.filter(fn (x) => x > 1)`,
  `xs.fold(0, fn (sum, x) => sum + x)`. The function's parameter types come
  from the collection; `map` gives an `Array` of what the function returns,
  `filter` the receiver's own kind (a Set stays a Set, a String a String, a
  Map a Map, walked as its `Map_Entry` values), `find` a `?T`, and `reduce`
  raises on an empty collection. Built-in method signatures can now declare
  type parameters of their own (`map`'s `U`, `fold`'s `A`), inferred at
  each call.
- **Short anonymous functions: `fn (x) => expression`.** The same as
  `fn (x) do result := expression end`: `nums.sort(fn (a, b) => b - a)`,
  `let double := fn (n: Integer) => n * 2`. The result type is the
  expression's when neither written nor given by the context, and a
  generic routine binds a type parameter only its function argument's
  result mentions from it (`map_all(words, fn (s) => s.length)` gives an
  `Array[Integer]`). An expression with no value (`fn (m) => print(m)`) makes
  a function with no result. `nex format` and the Emacs mode know `=>`.
- **A `fn` passed as an argument takes its types from the parameter.**
  `twice(fn (n) do result := n * 3 end, 2)`, `names.sort(fn (a, b) do ... end)`
  and `server.post("/x", fn (req) do ... end)` no longer need the parameter
  and result types written out, for methods, free and generic functions,
  constructors and function values alike (until now only a typed `let` could
  supply them). For a generic routine the other arguments bind its type
  parameters first. The types inferred are recorded by the type checker and
  written into the program before either backend runs.
- **`Iterable[T]` and `Cursor[T]` are real deferred classes.** `Array[T]` and
  `Set[T]` are `Iterable[T]`, `String` is `Iterable[Char]`, and `Map[K, V]` is
  `Iterable[Map_Entry[K, V]]`, so a parameter typed `Iterable[Integer]` takes
  an array, a set or a class of your own. `across` walks any `Iterable`, and
  its loop variable now has the element type for generic classes too
  (`across stack as x` over a `Stack[String]` gives Strings, not `Any`). A
  built-in cursor is a `Cursor[T]` (`[1, 2].cursor()` is a `Cursor[Integer]`,
  whose `item` is an `Integer`). A class that inherits `Cursor[T]` but leaves
  out one of its features, or declares `item` with the wrong type, is now a
  type error. Classes that only declare a `cursor()` method, and `inherit
  Cursor` without a type argument, still work.
- **`console` and `program` are predeclared.** Every program can write
  `console.print_line("hi")` (text without quotes, unlike `print`) and read
  `program.arguments`, `program.env("HOME")`, `program.working_directory` and
  so on, without creating anything first. They are read-only globals, usable at
  the top level and in every function and class, on both backends and in the
  REPL. A program that declares either name itself (a top-level `let`, a
  function, or its own `Console` or `Program` class) keeps its own, so existing
  programs are unaffected; a parameter, field or local of the same name shadows
  it.
- **New `Program` type** for the running program: `arguments`, `env`,
  `has_env`, `pid`, `working_directory` (the folder `nex` was started from, not
  the launcher's own) and `exit`.
- **New library `math/Random`** for pseudo-random numbers that can be
  repeated from a seed: `create Random.with_seed(42)` (or `make` for
  different numbers every run), with `uniform`, `below`, `between` and
  `gaussian`, plus a generic `shuffle(items, random)`. The same seed gives the
  same numbers on both backends. The digital map and neural network examples
  use it instead of their own generator.
- **Typed JSON reading.** `Json.read(text)` gives a `Json_Value`, read with
  `get(key)`, `at(i)`, `items`, `as_integer`, `as_real`, `as_string`,
  `as_boolean`, and whole arrays at once with `as_reals`, `as_integers`, ...,
  instead of narrowing every `Any` with `convert`. A mismatch raises an error
  that names the place: `Json: points[2].x is a string, expected a number`.
  The neural network example loads its model this way.
- **New `Real.format(places)`** gives the number as text with exactly that
  many digits after the point, never in E notation: `2.5.format(3)` is
  `"2.500"`, `0.00012.format(5)` is `"0.00012"`. It rounds like `to_fixed`
  (halves away from zero). The digital map and neural network examples use
  it instead of their own `fixed` helper.
- **New `Real` methods `sinh`, `cosh` and `tanh`.** `tanh` never overflows:
  `1000.0.tanh` is exactly `1.0`.
- **Java interop calls are much faster.** A call in a `with "java"` block used
  to be resolved from scratch every time it ran: every public method of the
  class scanned for the name, an overload picked, and, for a method of a JDK
  class its module keeps private (the `SunGraphics2D` behind every
  `Graphics2D`), the class's supertypes searched for an accessible declaration.
  Now each call shape is resolved once and remembered (`nex.types.reflect`),
  making exactly the choice it made before, with the same errors. Class names,
  constructors, static calls, fields and the compile-time-resolved calls are
  remembered too, and the JDK's access check is no longer repeated on every
  call. A class the REPL may redefine is never kept alive by any of this.
  On `graphics/Canvas` this makes changing the pen about 20 times faster and
  drawing a line, a circle or a picture 3 to 10 times faster; a whole map
  frame in `examples/digital_map` draws in 11 ms instead of 50.
- **Comparing and hashing objects is faster.** Structural `=` and hashing of
  compiled objects worked out each object's class name and the class's field
  names on every comparison; both are now remembered, so `=` on two small
  objects is about 5 times faster. Calls and field reads on another object
  (`obj.method()`, `obj.field`) no longer take their helper name apart on
  every call.
- **`Canvas.set_title`** names the window (`title` reads it back); the default
  is still "Nex Canvas".
- **`Canvas` without double buffering no longer copies the whole image on
  every drawing command.** The window shows the image being drawn on and
  repaints soon after, once for a burst of commands. Without a display, `show`
  no longer copies anything.
- **`Picture.grayscale` is about a thousand times faster**, done by one
  Java2D operation instead of a call per pixel, with exactly the same result
  (checked against all 16,777,216 colors).
- **Examples use the new features.** They write with `console` and read
  their arguments and folder from `program` instead of creating a `Console`
  or reading `NEX_USER_DIR`; the digital map and neural network projects use
  `math/Random`, `Real.format` and `Real.tanh` instead of their own
  generator and helpers (the neural network model was retrained with it),
  and the neural network, task tracker and HTTP calculator read their JSON
  with `Json_Value`. Their tutorials were updated to match.
- **Fixed:** `across` over a user class that inherits `Cursor` was rejected;
  `across xs.cursor()` failed with `--interpret`; and `convert` to `Cursor` was
  false for a built-in cursor on the compiled backend.
- **Fixed: under `--interpret`, a `let` inside an `if` branch overwrote an
  outer variable of the same name** instead of hiding it until the branch
  ended. Each branch now has its own scope, as on the compiled backend.

## 0.6.2 - 2026-10-22

- **New example: a next-letter predictor.** `examples/neural_network/` is a
  small neural network written entirely in Nex (matrix math, softmax,
  backpropagation, gradient descent, its own random number generator, with
  contracts checking shapes as it runs), trained on a word list, with an
  interactive word-completion program and a step-by-step tutorial (PDF).
- **A Nex file can run as a script with a `#!` first line.** With
  `#!/usr/bin/env nex` at the top and the execute bit set, `./script args`
  runs it. The parser skips that line (later lines keep their numbers), the
  `nex` launcher accepts such a file without the `.nex` extension, runtime
  errors still give line numbers for it, and `nex format` keeps the line.
- **Fix: `nex format` no longer damages code.** It rebuilt each file from
  the parse tree, which dropped comments, top-level `let`s and other
  statements, and printed some constructs wrongly (`constructors` for
  `create`, `'c'` for `#c`): on the repository's own examples its output
  failed to parse for most files and changed the program for the rest. It
  now changes only indentation (and trailing spaces), from the structure of
  class sections, routine clauses, blocks, and case/match/select clauses,
  keeping comments, blank lines and the layout inside each line as written.
  Whether class sections and routine clauses sit flush with their header or
  one level in follows how the file already writes them. A continued line
  keeps its alignment. Before writing, it checks the result still parses to
  the same program, and leaves the file alone if not.
- **Emacs indents as `nex format` does.** `nex-mode`'s indentation is now a
  port of the formatter's indentation pass, so the two always agree: class
  sections and routine clauses (`feature`, `require`, `do`, `ensure`), blocks,
  case/match/select clauses and continued lines are indented by the same
  rules.
- **Fix: a feature called on a `callN` result dispatches on its type in
  compiled code.** `xs.tail.call0().first` typed the call as `Any` and failed
  for want of an `Any` dispatch entry for `first`; the call now takes the
  function's declared return type.
- **Calling a field with parentheses names the field.** `x.f()` where `f` is a
  field now says `f` is a field, not a routine, and suggests `x.f` without
  `()`, or binding a function-typed field first (`let f := x.f` then `f(...)`),
  instead of the generic "not a feature" message.
- **Fix: a class constant defined from another constant compiles.** With
  `SIZE = SYMBOLS.length`, the compiled backend inferred `SIZE`'s type where
  it was read without the declaring class's context, so the read named a
  field the class did not have; the program failed to link and quietly ran
  on the interpreter instead.
- **Fix: `declare type` aliases are seen through.** A routine returning an
  alias of a type with a zero value (`Vector = Array[Real]`) starts with that
  zero value, an empty array, as one returning `Array[Real]` does, instead
  of being rejected for not assigning `result` (and starting as nil in the
  interpreter). `across` over an alias-typed value yields its element type
  (Real), not Any. A field of an alias type starts at the zero value too.
- **Fix: the interpreter interns a file without a class of its name.** A file
  loaded with `intern` may hold only functions, or classes named otherwise,
  as the compiled backend always allowed; the interpreter required a class
  named after the file.
- **Class invariants are checked on entry to qualified calls too.** As in
  Eiffel's run-time checking, `x.f` checks `x`'s invariant before `f` runs as
  well as after. This catches a callback into an object whose routine has
  broken its invariant for a moment (furtive access), and a change made
  through a shared reference (reference leak), before the called routine
  runs on the inconsistent object; the error says the invariant was already
  broken on entry instead of blaming the called routine. Calling `this.f`
  while the invariant is broken now fails; call `f` unqualified instead.
  Classes with no invariant in their hierarchy no longer pay for any check.
  `--skip-contracts` turns both checks off.
- **Fix: an invariant clause may name a zero-argument query without parens
  in the interpreter** (`consistent: total = sum`), and a clause calling the
  object's queries qualified (`this.q`) no longer recurses forever there.
- **`across` over an Array, String or Set is much faster in compiled code.**
  When the target is statically an `Array`, `String` or `Set`, the loop is
  compiled as an indexed walk, as fast as a hand-written `from` loop, instead
  of three dynamic cursor calls per element: about 40x faster for an Array
  than before. A Set is walked through a copy taken once, so adding to it
  inside the loop does not extend the loop, as before. Other targets (maps,
  `Any`, user cursors) still use the cursor, but the built-in cursors are now
  called directly, about 12x faster than before. Array operations (`get`,
  `add`, `length`, `slice` and the rest) no longer use reflection on either
  backend.
- **Faster method calls and invariant checks in compiled code.** A call
  `x.f(...)` on a user object no longer builds the routine's name or walks
  its arguments on every call, and compiled code no longer looks up each
  runtime helper by name on every call (the lookup is now done once per call
  site). Each call site also remembers the routine it last called and for
  which class, so a call on an object of the same class as last time skips
  the lookup altogether, and Java's per-call access check is no longer run;
  a call between two objects inside a routine went from about 33 ns to about
  20 ns. A class invariant check costs about a third of what it did.
  Together these make a call in a tight loop about 3x faster, or about 7x
  faster with a small invariant.
- **Calls between user objects are JVM interface calls in compiled code.**
  For each routine name and arity a program uses, the compiler generates a
  small interface (`nex/dispatch/F_<name>$<arity>`, and `U_...` for a
  routine's unchecked twin) that every class with that routine implements, its
  own or inherited. A call `x.f(...)` is then an interface call that the JVM
  can inline, rather than a call by reflection: about 5 ns instead of 20 ns.
  `this.f(...)` and an unqualified call in inherited code, which may reach an
  heir's override, now find the object that runs the routine through the
  object's own links (and a per-call-site cache) and call it the same way:
  about 2.5x faster. A class invariant is checked through a fixed runtime
  interface, also without reflection, about 2.5x faster. A nil, interpreter or
  Java receiver takes the general path as before. A jar carries the
  interfaces it uses as class files; two Nex jars on one classpath carry
  identical copies, and either serves both.
- **Routines take and return Integer, Real, Boolean and Char unboxed in
  compiled code.** Each class routine is compiled to a typed method, whose
  parameters and result are JVM `long`, `double`, `boolean` or `char` where
  declared as one of these types, and a wrapper of the general
  `(state, Object[]) -> Object` signature that interfaces and the runtime
  call. An unqualified call to a routine of the object's own class, and a
  call `x.f(...)` whose receiver has the routine as `x`'s static type
  declares it (through a typed dispatch interface,
  `nex/dispatch/T_<name>$<arity>$<types>`), call the typed method directly:
  no argument array and no boxing. A recursive `fib(32)` went from about
  48 ms to about 7 ms, about what the same code takes in Java, and a loop of
  two calls between objects is about 2x faster. An heir's forwarding stub for
  an inherited routine, and the checked routine of a class with an
  invariant, are typed the same way, so calls to them are typed too, and so
  are `this.f(...)` and an unqualified call in inherited code (through
  `nex/dispatch/S_...` for a routine's unchecked twin), and calls made from
  top-level code and top-level functions. A receiver that redeclares the
  routine with other types takes the general call as before. Error traces
  are unchanged.
- **Integer and Real math methods compile to JVM instructions.** On an
  Integer or Real value, `to_real`, `to_integer`, Integer's `min` and `max`,
  and Real's `sqrt`, `cbrt`, `exp`, `log`, `log10`, `power`, `sin`, `cos`,
  `tan`, `asin`, `acos`, `atan`, `atan2`, `hypot`, `to_radians`,
  `to_degrees`, `sign`, `abs`, `is_nan` and `is_infinite` are emitted as the
  JVM operations they stand for (`Math.sqrt`, a long-to-double conversion,
  ...), computing exactly what the runtime's methods compute, rather than
  calls into the runtime with boxed values. A loop of Real arithmetic calling
  `to_real` and `sqrt` went from about 1.1 s to about 75 ms for 20 million
  iterations. Real's `round`, `floor`, `ceiling` and `truncate`, and
  `to_string` without a base on an Integer or Real, are emitted the same way;
  a value with no Integer (NaN, an infinity, or out of range) still goes to
  the runtime's method, so it raises exactly the error it always has.
- **A compiled file's top-level variables are JVM locals when only its
  top-level code uses them.** A top-level `let` that no function, class,
  closure or `spawn` body mentions is no longer read and written by name in
  the session's map of top-level values. A top-level loop over such
  variables is about 3x faster. The REPL, whose variables later inputs see,
  is unchanged.
- **Fix: defining all of a compiled file's classes in one loader no longer
  fails with a duplicate dispatch interface.** A compiled file includes its
  dispatch interfaces for a jar; a class that names one defines it first,
  and an explicit definition of it afterwards is now a no-op.
- **Fix: Real's math methods (`sqrt`, `exp`, `log`, ...) no longer pay for a
  wrapper on every call.** Their signature was attached with `with-meta`,
  which wraps a function in one that rebuilds its arguments as a sequence on
  each call.
- **Built-in methods are called directly in compiled code.** A method of a
  String, Integer, Real, Char, Boolean, Byte, sized integer, Console, Process
  or Map_Entry value (`abs`, `to_upper`, `char_at`, ...) is looked up once,
  when the runtime loads, and called directly, rather than found by the
  value's type and the method's name on every call. That cut the cost of a
  call like `n.abs` from about 100 ns to about 20 ns. Methods on `Any`,
  `Cursor` and `Comparable` values, whose runtime type varies, are looked up
  as before.
- **Sound with `lib/audio`.** `audio/Sound` plays short effects loaded from
  WAV, AIFF or AU files, or generated with `Sound.tone`, overlapping up to
  `voices` copies. `audio/Music` plays recorded tracks and `audio/Midi_Song`
  plays MIDI files or a `audio/Midi_Score` written note by note, both through
  the stopped/playing/paused state machine of `audio/Track`. `audio/Synth`
  plays notes live on Java's General MIDI synthesizer, with names for
  instruments and drums in `audio/Midi`. Without a sound device, or with
  `NEX_AUDIO=off`, everything still runs and counts what it was asked to
  play, silently. See `docs/ref/audio.md` and `examples/audio_example.nex`.
- **Fix: a Java object whose class shares a simple name with a Nex class is
  called as a Java object.** Both backends recognised compiled Nex objects by
  simple class name alone, so, for example, a `javax.sound.midi.Track` was
  taken for an instance of a Nex class `Track`. Only classes the compiler
  generated count now.
- **Fix: the name bound by `if ?x as name` or `convert ... to name` is local.**
  The def-before-use check for globals read it as a read of any global of the
  same name declared later in the program, and rejected the program.
- **Pixel access and image operations on `graphics/Picture`.** Read and set
  pixels by `(col, row)` from the top left, as a `Color` (`get`/`set`), as
  `0xRRGGBB` (`get_rgb`/`set_rgb`) or as `0xAARRGGBB` (`get_argb`/`set_argb`).
  `Picture.make(w, h)` makes a blank, transparent picture and
  `Picture.from_java` copies a `BufferedImage`. New operations are `fill` and
  `save`, plus `cropped`, `scaled`, `flipped_horizontally`,
  `flipped_vertically`, `rotated_left`, `rotated_right` and `grayscale`, which
  return a new picture. `clone` copies the pixels. A loaded picture is now
  held as ARGB, so every pixel can take any color exactly.

## 0.6.1 - 2026-10-15

- **Pictures on `graphics/Canvas`.** `graphics/Picture` loads a PNG, JPEG, GIF
  or BMP file, and `Canvas.picture` draws it centred on a point, at its
  natural size or scaled and rotated, keeping PNG transparency. See
  `examples/graphics_sprite_example.nex`.
- **Fix: `Canvas.save` and `Picture.load` resolve relative file names against
  the directory `nex` was started from**, not the Nex install directory the
  launcher runs in.
- **Math on `Real`.** `floor`, `ceiling` and `truncate` (to `Integer`);
  `sqrt`, `cbrt`, `exp`, `log`, `log10`, `log2`, `power`; `sin`, `cos`,
  `tan`, `asin`, `acos`, `atan`, `atan2`, `to_radians`, `to_degrees`; and
  `sign`, `clamp`, `hypot`. Real results follow IEEE-754 like division, so
  `(-1.0).sqrt` is `NaN`; the `Integer`-returning rounders raise for `NaN`,
  infinities and out-of-range values. New constants `Real.PI` and `Real.E`.
- **`Real.round` raises for `NaN`, infinities and out-of-range values.** It
  used to return `0` for `NaN` and saturate out of range, as Java's
  `Math.round` does. Rounding of ordinary values is unchanged.
- **Mouse and keyboard input for `graphics/Canvas`.** `mouse_x`/`mouse_y`
  (user coordinates), `is_mouse_pressed`, `has_next_key_typed`/`next_key_typed`
  and `is_key_pressed(Key.LEFT)`, polled as in StdDraw. `graphics/Key` names
  the key codes. `graphics/Canvas_Input` holds the state and can be fed
  directly, to test input handling without a window. Works on both backends.
  See `examples/graphics_input_example.nex`.
- **Fix: `get`, `length` and the other Any-protocol names on a Java object
  inside `with "java"`.** On the compiled backend, `table.get(k)` on an `Any`
  holding a `ConcurrentHashMap` (or `n.get()` on an `AtomicInteger`) failed
  with "Method not found on type: get". It now falls back to the Java method,
  as the interpreter already did.
- **Fix: a Java `int` result is a Nex `Integer` on the interpreter.** It
  stayed a `java.lang.Integer`, which compared equal in Nex but did not match
  an `Integer` used as a key in a Java collection.
- **`graphics/Canvas`: a 2D drawing library.** Lines, points, circles,
  squares, rectangles, polygons and text in user coordinates, with
  centre-based shapes, pen color and radius, fonts, double buffering for
  animation, and saving as PNG, JPEG, GIF or BMP. It draws offscreen and opens
  a window only on `show`, so it also runs headless. `graphics/Color` and
  `graphics/Font` are immutable values with contracts and named constants
  (`Color.RED`, `Font.SERIF`). Written in Nex on Java2D/Swing. See
  `docs/ref/graphics.md` and `examples/graphics_example.nex`.
- **Fix: a class constant may construct its own class.**
  `RED = create Color.make(255, 0, 0)` inside `Color` failed to typecheck with
  "Constructor not found", because constant types were inferred before the
  class's constructors and routines were registered.
- **Fix: a constructor can call its class's private routines on the
  interpreter.** It failed with "Method not found in parent".
- **Fix: mixed Integer/Real arithmetic on a field inside `with "java"`.** On
  the compiled backend `k.a / 255.0` (an `Integer` field) was an integer
  division, giving `0`, and at top level it failed with "Unsupported JVM stack
  coercion".
- **Local functions.** A `function` may be written inside a routine or any
  other block. It is a closure bound to its name — `function f(...) ... end`
  there means `let f := fn (...) ... end` — so it captures the enclosing
  locals, may call itself, and can be returned as a value. It was a syntax
  error before.
- **Contracts on `fn`.** An anonymous function takes `require`, `ensure` and
  `rescue` clauses, as a named routine does.
- **`hash` is a feature of `Any`; `Hashable` is gone.** Every value has
  `hash`, as it has `equals`: `[1, 2].hash`, `p.hash` on a plain class, and
  `hash` on an `Any`-typed value now work (the last one used to type-check and
  then fail on the compiled backend). It is the structural hash `Map` and `Set`
  already used, and a class's `hash` override still takes its place. Remove
  `inherit Hashable` and `-> Hashable` constraints: every type now qualifies.
- **Fix: `clone` on the compiled backend.** `p.clone` on a user class was
  rejected as unsupported; on an `Any`-typed value it returned the object
  itself, so changing the "copy" changed the original; and cloning an `Array`,
  `Map` or `Set` shared the objects in it. A clone is now a deep copy, as on
  the interpreter, and a class's own `clone` still takes its place. Objects
  shared or cyclic in the original stay so in the copy.

## 0.6.0 - 2026-10-09

- **Fix: redefining a class in the REPL reaches everything built on it.** A
  subclass kept its parent's old definition (a feature added to the parent
  was "not found"), and a class or function creating the redefined class
  kept creating the old version. Classes and functions compiled against it
  are now recompiled with it.
- **Fix: REPL closure made by a method on a new object.**
  `print((create K.make(3)).scaler.call1(5))`, where `scaler` returns an `fn`
  using a field, failed with "Undefined variable: __closure_this__" whenever
  the input ran on the interpreter.
- **Fix: calling a function redefined with other parameters.** In the REPL,
  code compiled against a function's earlier parameter list failed with
  "Index 1 out of bounds for length 1"; it now says "`g` takes 2 arguments,
  but this call passes 1" and that the calling code needs defining again.
- **Fix: with `:typecheck on`, the REPL showed an assignment's type as `Any`**
  (`n := 6` echoed `Any 6`); it shows the variable's type.
- **Fix: REPL internal error after calling a function that returns a
  closure.** With `function partial(f: Function, x: Any): Function` returning
  an `fn`, a later `let g := partial(add, 10)` printed its value and then
  failed with "Internal error: ... attempted duplicate class definition for
  nex.repl.AnonymousFunction_1_...". Recompiling the session's functions
  defined the anonymous function's class twice, once from the session's
  remembered classes and once collected again from the function bodies.

## 0.5.9 - 2026-10-09

- **Breaking: some earlier programs are rejected or read differently.**
  In a script or a routine, `x = 5` standing alone (a comparison whose answer
  is thrown away, almost always meant as `x := 5`) and a function named but
  not called (`hello` for `hello()`) are now type errors; REPL input is
  exempt. A line starting with `(` after a `let` or assignment now starts a
  new statement instead of continuing the value. The text of `exception` in a
  `rescue` changed for an invalid number (`Not a valid number: "abc"`) and for
  `Map.get` of a missing key, and many type-error messages are reworded (see
  below). The installer now requires Java 17 or later, which Nex already
  needed to run.
- **Faster startup: an installed `nex` now starts in about 0.6-1.5s instead
  of 5-7s.** `install.sh` compiles Nex ahead of time into `nex.jar`
  (`clojure -M:dist`), and the `nex` command runs it with plain `java`
  instead of loading Nex's Clojure source through the Clojure CLI on every
  run. After the first run, a JVM class-data cache (an AOT cache on Java 25+,
  AppCDS on Java 17-24) is built in the background in `~/.cache/nex`;
  `NEX_JVM_CACHE=off` disables it. Running `bin/nex` from a source checkout
  is unchanged. When it has to install Java, the installer now prefers
  Java 25.
- **Fix: the installer works on fresh machines.** It requires Java 17+ and
  Clojure CLI 1.11.1.1420+ (installing or upgrading them), uses `sudo` only
  when the install directory needs it, verifies the install by running a
  program, and no longer exits with an error after a successful install.
- **Clearer errors for four common beginner mistakes.** `greet "Bob"` and
  `print "hi"` (arguments without parentheses) are rejected with "Missing
  parentheses: ... `greet("Bob")`" instead of silently doing nothing or
  failing with an internal compiler error. `x = 5` written for `x := 5`, and a
  function named but not called (`hello` for `hello()`), are rejected
  anywhere in a routine or script, not only as a routine's last statement;
  REPL input is exempt, since the REPL shows the value. `Counter.make(1)`
  without `create` now says to write `create Counter.make(1)` (it used to
  print a sentence with the class name missing). A builtin's name alone, such
  as `print`, now runs as a call with no arguments instead of crashing the
  compiled backend.
- **Syntax errors name the habit from another language.** Instead of parser
  wording ("no viable alternative at input", "token recognition error") at
  the place parsing failed, a syntax error now points at the likely mistake
  and says what Nex writes: `else if` (`elseif`), `&&`/`||` (`and`/`or`),
  `;`, `//` comments (`--`), `+=` (`x := x + 1`), `xs[0]` (`xs.get(0)`),
  braces for blocks, a string never closed (at the line where it starts, not
  where parsing gave up), a field with no type, fields outside a `feature`
  section, and a block whose `end` is missing (naming the `if`, loop, class or
  function and its line). `return`, `while`, `for`, `println`, `printf`,
  `puts` and `echo` now say what Nex uses instead of "Undefined function".
  Any parser message left over loses its jargon too.
- **Runtime errors say where they happened.** `nex file.nex` now follows the
  error message with its line and the calls that led there (`at line 9, in
  Stack.pop` / `called from line 14, in drain`), read from the compiled
  program's stack trace; a deep recursion is shown once, with a repeat count.
  A broken contract says whose obligation it was: a precondition blames the
  call ("The call at line 8 does not meet the precondition `non_negative` of
  sqrt_int."), a postcondition or invariant the routine ("double, called at
  line 8, does not deliver its postcondition `doubled`."). A stack overflow
  is reported as too many nested calls, not `java.lang.StackOverflowError`;
  an invalid number names its input (`Not a valid number: "abc"`); a
  substring's range reads `Range 1 to 10` instead of Java's `[1, 10)`; and
  `Map.get` of a missing key names the key and points to `has_key` and
  `try_get`. The last two messages also change the text of `exception` in a
  `rescue`.
- **Type errors say what to write instead.** A misspelled or foreign member
  name names the class and suggests the likely one: "`increment` is not a
  feature of Counter. Did you mean `inc`? Counter has: inc, value."
  (`lenght` → `length`, `size` → `length`, `toUpperCase` → `to_upper`); it
  lists routines as well as fields, and replaces both "Undefined field" and
  "Method not found". A wrong argument names its parameter ("Argument `b` of
  `add` should be Integer, but got String"), a wrong assignment names its
  variable, and both suggest the conversion (`.to_real`, `.round`,
  `.to_string`, `.to_integer`), explaining that `7 / 2` is 3. The `result`
  errors spell it `result` and give a line. A constructor's argument count
  reads like a function's.
- **A line starting with `(` after a `let` or assignment is its own
  statement.** `let y := x + 1` followed by `(x + y).to_string` used to be
  read as one expression, failing with "Undefined variable: y"; statements
  already worked this way.
- **New beginner error-message regression suite** in `test/beginner_errors/`:
  one program per common mistake, with the message it must produce. Cases
  whose message still needs work are recorded as `pending`.

## 0.5.8 - 2026-10-07

- **Breaking: `x /= nil` no longer narrows a field.** Any call, or another
  task, may reset a field between the check and the use, so `if f /= nil then
  clear() f.m() end` type-checked and then failed with a void error. Bind the
  field to a local with the object test: `if ?f as g then g.m() end`.
  `lib/net/tcp_socket.nex` and `lib/net/server_socket.nex` are updated.
- **Fix: overrides of builtin protocol routines are checked for variance.**
  `equals(other: Rational)` narrows `Any`'s `equals(other: Any)`, and
  `compare(other: Box)` in a class inheriting `Comparable` narrows
  `compare(a: Any)`, but both were accepted: the override check only walked
  user-declared ancestors, never the implicit `Any` or the builtin
  `Comparable`/`Hashable`, and it let an inherited `Any` parameter pass for
  any narrower type. Both are now rejected at the definition. Keep the `Any`
  parameter and narrow inside with `convert other to r: Rational then ... end`.
  Narrowing a user ancestor's `Any` parameter (or `?Any`) is rejected too.
  An `enum`'s generated `compare` now takes `Any` to match, and raises when
  given something other than a member of that enum.
- **Fix: four more variance holes closed.**
  - A function value with an `Any` parameter or return no longer conforms
    by wildcard: `fn (x: Integer)` is not a `Function(x: Any)`, and
    `fn (): Any` is not a `Function(): Integer`. (A `Void` return still
    accepts any function, since its result is discarded.)
  - `?` inside a function type is no longer ignored: `fn (x: Dog)` is not a
    `Function(x: ?Dog)` (it could be passed `nil`), and `fn (): ?Dog` is not
    a `Function(): Dog`.
  - Under multiple inheritance an override must conform to the routine
    inherited along every `inherit` clause; only the first was checked.
  - An override naming the heir's own generic parameter is checked instead of
    skipped: `Stack[E] inherit Container[E]` can no longer redefine
    `store(x: E)` as `store(x: Integer)`, and `take(x: E)` cannot redefine
    `take(x: Any)`.
- **Fix: nil-check narrowing ends when the variable may be nil again.** A
  narrowed local stayed narrowed after `x := nil` (in the same block, in a
  branch, or in a loop body that runs again), inside a closure that runs after
  such an assignment, after a call to a closure or `spawn` body that assigns
  it, and even for a nested `let x` shadowing it. All of these are now
  rejected. Assigning an attached value keeps the narrowing, and an assignment
  in one branch of an `if` or `match` does not affect the others.
- **Fix: class invariants are type-checked.** The checker read each clause
  from the wrong AST key, so no `invariant` was ever checked: an undefined
  name, a non-Boolean clause, or `rate >= 0` on a `Real` all passed and failed
  later or never. They are now errors like in `require`/`ensure`, with the
  clause's line. `examples/emacs_demo.nex` compared a `Real` with Integer
  literals in its invariant and is fixed.

## 0.5.7 - 2026-10-06

- **Change: repeated inheritance follows the Definition.** A class that
  reaches a common ancestor along two paths (`Both inherit Left, Right`, both
  inheriting `Counter`) holds one copy of that ancestor's fields per path.
  A bare call or `this.f` made by inherited code runs the override nearest the
  object along that code's own path, and otherwise stays on that path, so
  `bump_right` calling an inherited `bump` changes `Right`'s copy. It used to
  change `Left`'s on the compiled backend, and the interpreter kept a single
  shared copy. A client, and an unqualified reference in the heir, still use
  the first path in `inherit` order; `Right.count` and `Right.bump()` pick
  `Right`'s. The class invariant is checked on every copy, and `=` compares
  every copy. Definition of Nex §5.4 has the rule.
- **Change: the right operand of every `and` sees the left's narrowing**, not
  only in an `if` or `when` condition. `require ok: b /= nil and b.n > 10`,
  `result := x /= nil and x > 5` and `print(x /= nil and x.v > 0)` now type
  check. The narrowing ends with the `and`, and `or` still narrows nothing.
- **Change: a broken precondition that combines an override's `require` with
  inherited ones names the failing assertion of each alternative**,
  `Precondition violation: positive or is_neg_one`, ancestor first, instead
  of the synthetic `inherited_or_local_require`. Within an alternative of
  several assertions it names the first that failed. The exception's `label`
  is that same text.
- **Change: a precondition added below a first declaration that has none is a
  type error.** Such a declaration accepts every call, and an override's
  `require` is OR-ed with what it inherits, so the added precondition could
  never be checked. Until now it was enforced, which broke substitutability:
  a call that was valid through the parent type failed on the heir. State it
  on the first declaration instead, which may be a deferred one. At run time
  the effective precondition is now empty in this case.
- **New: a deferred routine can carry a contract.** `f(x: Integer) require
  positive: x > 0 deferred`, with an optional `ensure ... end` after
  `deferred`. Every implementation inherits it, on both backends.
- **New: a `match` clause that can never match is a type error.** With
  `o: Opt[Integer]`, a clause `Some[String](...)` is rejected ("Some[String]
  does not conform to Opt[Integer]: its type arguments differ, so this clause
  can never match"). In generic code, where the subject's argument is a type
  parameter, the clause is accepted and decided at run time.
- **Fix: a runtime type test checks type arguments.** `convert x to s:
  Some[String]`, a `match` clause `Some[String](...)`, and a field pattern
  `content: Some[String](...)` used to test the class alone, so a
  `Some[Integer]` passed them: the interpreter then bound the `Integer` as a
  `String` and carried on, and the compiled backend failed later with "a value
  was not of the expected type". The test now also requires the value's type
  arguments to match, mapped through its `inherit` clauses (so a heir that
  reorders them is handled), as the Definition says (a `Some[Integer]` is not
  a `Some[String]`). An argument erased in generic code — an object made by
  `create Some[T]` inside a generic function — is not known, and still matches
  any argument.
- **Fix: inherited contracts read the override's parameter names.** An
  override that renamed a parameter (`f(n: Integer)` for an inherited `f(x:
  Integer) require x > 0`) failed with "Undefined variable: x" in the
  interpreter, and with an internal lowering error in the compiled backend. A
  parameter that would capture another name the inherited contract reads,
  such as a field, is now a type error.
- **Fix: an empty `do end` routine in a deferred class is an ordinary
  routine.** The compiled backend treated it as deferred, while the type
  checker let a heir inherit it. Calling it then failed to link and the
  program fell back to the interpreter.
- **Fix: `nex format` keeps deferred routines and classes deferred.** It
  printed `f() deferred` as `f() do end` and dropped the `sealed`/`deferred`
  class prefixes.
- **Fix: type arguments written at a call fix the instantiation.**
  `total_area[Circle](xs)` with `xs: Array[Shape]` type-checked, because the
  binding inferred from the argument replaced the written one. The argument
  must now conform to the parameter as the written type arguments instantiate
  it, through a function value pinned with them too (`let f :=
  total_area[Circle]`).
- **Fix: a constructor that delegates no longer checks the invariant early on
  the compiled backend.** Every constructor checked it before returning, so
  `super.make(b)` checked the object's invariant before the delegating
  constructor had set its own fields. It is now checked once, when the
  outermost `create` returns, as the Definition says and the interpreter
  already did. In the interpreter, an invariant that calls one of the
  object's queries (`a < limit()`) failed with "Undefined function" when
  checked on creation.
- **Fix: the REPL reads a deferred routine with an `ensure` clause, and a
  multi-line `union` or `enum union`, as one input.** Their closing `end`
  was not counted, so the REPL evaluated the input one line early and
  reported a syntax error. `s.union(t)` is still a call.
- **Fix: a qualified class name works in REPL inputs after its `intern`**
  (`create time/Date_Time.now`, or a field or `let` typed `time/Date_Time`);
  it failed with "Undefined class: time.Date_Time". An input that failed
  before it ran no longer prints the previous input's output again ahead of
  its error.
- **Fix: the Emacs mode indents a `deferred` routine body like `do`**, level
  with `require` and the routine's signature, rather than one level in.

## 0.5.6 - 2026-10-05

- **Change: a failure the language raises reaches `rescue` as an object of a
  built-in exception class.** `exception` used to hold the failure's message
  string; it now holds an instance of `Division_by_Zero`,
  `Precondition_Violation`, `Index_Out_Of_Bounds` and so on
  (`lib/lang/exception.nex`, Definition of Nex Appendix B.7), so a handler can
  tell failures apart with `convert` or `match`. Each has a `message`, and its
  `to_string` is that message, so `"failed: " + exception` and
  `exception.to_string` read as before; `print(exception)` now prints the
  message without quotes. A contract violation carries the failed assertion's
  `label`. A value raised with `raise` is not wrapped. A program may inherit
  `Exception` for failures of its own. The library is interned automatically
  into any program with a `rescue` or that names one of its classes. An
  uncaught `raise` of an object is now reported through its `to_string`
  rather than as a JVM identity (`Division_by_Zero@8b3c6622`).
- **Change: `to_string` on a `String` is the text itself.** `String` had no
  `to_string` of its own and fell back to `Any`'s, which quotes it, so
  `"x: " + s.to_string` read `x: "abc"`. The same held for a `String` or `Char`
  in an `Any`-typed value on the compiled backend, including a rescued
  `exception`. Strings inside a collection are still shown quoted.
- **Change: an object's class invariant is checked on creation and around
  qualified calls only**, following Eiffel: when a constructor returns, and on
  entry to and exit from `x.f` and `this.f`. An unqualified call `f` from
  inside the class checks nothing, so a method may break the invariant while
  it works, provided it holds again when the qualified call returns.
- **Change: generic arguments are invariant.** `Box[Dog]` is no longer
  accepted where a `Box[Animal]` is expected, and the same goes for `Array`.
  A generic heir still conforms to its parent: `Labelled_Box[Dog]` is a
  `Box[Dog]`. Assigning an `Any` to a concrete type now needs a `convert`
  through generics too.
- **Change: a `when` expression has the join type of its branches** — the
  narrowest type both conform to (`Dog`/`Fish` gives `Animal`), or `Any` when
  there is none (`1`/`"a"`, and `1`/`2.5`, so `+ 1` on the result is a type
  error); a `nil` or optional branch makes it optional. This fixes the
  unsound `when c then dog else animal end` being typed `Dog`.
- **Change: the arguments of `f.call1(x)` and `adder(1)(x)` are type checked.**
  Calling a function value through its call protocol, or calling the result of
  a call, returned the declared result type but never compared the arguments
  with the function's parameters, so a wrong type or count failed only at run
  time. Both are now checked as a direct `f(x)` is, with the same messages.
- **New: `convert` to a refinement type tests its predicate.** With
  `declare type Quantity = Integer where n: n > 0`, `convert x to q: Quantity`
  is `true` only for an `Integer` satisfying the predicate, and otherwise
  `false` with `q` nil, as the Definition says; it used to be rejected. A
  `field: Quantity` type pattern in a `match` now works the same way. In the
  REPL, a `convert` to a refinement or plain alias declared in an earlier
  input now resolves it too, instead of silently yielding `false`.
- **Fix: `repeat` no longer loops forever on a negative or shrinking bound.**
  It stopped only when its counter *equalled* the bound, so `repeat 0 - 1`, or
  a body that lowered the bound below the counter, never ended. It now stops
  when the counter reaches or passes the bound.
- **Fix: a `match` guard can see the bindings of type tests and nested
  patterns.** `Circle(radius: Real) if radius > 1.0` and
  `Labelled(inner: Circle(radius as r)) if r > 1.0` failed with "Undefined
  variable". Patterns nested two deep, which were rejected outright, now type
  check and run.
- **Fix: a closure can capture a name a condition binds.** On the compiled
  backend, a closure using a variable bound by `convert e to x: T` or
  `?e as x` — later in the same `and` chain, in the `then` branch, in a `when`,
  or in a match guard or body — and a closure in a match body using a
  destructured field, failed with "Unable to infer expression type during
  lowering". The variable is captured at its narrowed type.
- **Fix: a constructor may delegate to a grandparent's constructor on the
  compiled backend** (`A.make(...)` from `C inherit B inherit A`), as the
  Definition allows; it used to be refused as an unsupported construct.
- **Fix: `f.call1(x)` on a function value compiles.**
- **Fix: closures capture variables natively on the compiled backend.** A
  closure that captured a variable used to run on the tree-walking
  interpreter even in a compiled program; it now compiles to a class of its
  own, and a compiled program never loads the interpreter. `--interpret` and
  the debugger still use it.
- **Fix: a program calling the http builtins gets their library classes.**
  `http_get(...).status()` with no `intern net/Http_Client` failed to compile;
  the library is now interned automatically, as for `net/Http_Server`.
- **Fix: dispatch from inherited code.** On the compiled backend, an
  unqualified call `f` made from a routine a subclass inherits now runs the
  subclass's override, as `this.f` does and as the interpreter always did.
- **Fix: `and` narrows every conjunct.** `if x /= nil and y /= nil then
  x.v + y.v end` now type checks, in `if` and `when` and in longer chains. An
  `or` still narrows nothing.
- **Fix: a generic heir's constructor.** A class inheriting an instantiated
  generic (`class Dog_Box inherit Box[Dog]`) can call `super.make(v)` or use
  the inherited constructor.
- **Fix: crashes in the compiled backend** when calling a grandparent's
  routine by name (`Animal.name()` inside `Puppy`), when passing a `convert`
  directly as an argument (`print(convert a to d: Dog)`), and in a closure
  referring to `this`. A failed `convert` evaluates to `false`, not `nil`.
- **Fix: `char_at` out of range raises `Index_Out_Of_Bounds`.** The
  interpreter returned `nil` and the compiled backend leaked a JVM
  null-pointer message.
- **Fix: clearer errors.**
  - `retry` outside a `rescue` in top-level code is a compile-time error
    ("…found it elsewhere in top-level code"), not an internal error of the
    compiled backend.
  - An out-of-range `Integer` literal reports
    `Integer literal out of range -9223372036854775808..9223372036854775807:
    …` instead of the host's `For input string`.
  - Messages about a free function name the function rather than its
    internal `call0` (`Function 'f' uses Result but does not declare a return
    type`), and an anonymous function is called one.
  - Integer overflow on the compiled backend reports `Arithmetic overflow`
    inside a `rescue` too, not the JVM's `long overflow`.
- **Docs:** the Definition of Nex is brought up to date with the
  implementation (field patterns, loop and `spawn` `rescue` clauses, generic
  type aliases, `await_all`/`await_any` as free functions) and gains
  Appendix B.7 on the built-in exceptions; the reference gains an Exception
  Classes page.

## 0.5.5 - 2026-10-02

- **Fix: a loop `variant` must now be non-negative.** The README always said
  the variant "never falls below zero", but only strict decrease was checked,
  so a loop could count down through `-1, -2, ...` without complaint. Both
  backends now fail with `Loop variant must be non-negative` when the variant
  evaluates below zero (checked each time it is evaluated, before the body).
  A loop whose variant legitimately went negative needs a different variant,
  e.g. `variant i - lo` instead of `variant i`.
- **Fix: a class inheriting a constructor from a qualified parent compiles.**
  `class Premium inherit finance/Account` (where `Account` collides with
  another interned class) fell back to the interpreter because the inherited
  constructor shim could not resolve the parent.
- **Change: a local no longer shadows an interned module name outside its own
  routine.** `trade.ship(x)` is a qualified call unless `trade` is bound in the
  enclosing routine/class (or globally).
- **Change: a trailing expression is no longer a routine's return value.** The
  compiled backend used to return a routine's last statement when it was an
  expression and nothing before it assigned `result`
  (`function twice(n: Integer): Integer do n * 2 end` returned 10). The
  interpreter never did (it returned 0), the rule was undocumented, and a
  `result :=` anywhere earlier — even in a branch that never ran, or inside a
  nested `fn` — silently switched it off. A routine now returns only what
  `result` holds on exit: its explicit `result :=` assignments, or the return
  type's zero value (`0`, `0.0`, `false`, `[]`, `{}`, `#{}`, `nil`). A return
  type with no zero value (`String`, an attached class) must still assign
  `result` on every returning path, as before.
- **New: a routine body may not end in a discarded value.** Since a trailing
  expression is not returned, `do n * 2 end` would compute a value and silently
  drop it. The typechecker now rejects a function, method, `fn`, constructor or
  `spawn` body whose last statement — or the last statement of any branch of a
  trailing `if`/`case`/`match`/`do` — is a value-only expression (a literal,
  name, operator, `when`, collection literal or `fn` value), and suggests the
  `result := ...` it probably meant. Calls are still allowed there, since they
  may be made for their effect. Top-level statements, and so REPL input, are
  unaffected.
- **Fix: `nex format` corrupted unary expressions.** `-n` was rewritten as
  `-nil` and `not b` as `notnil`.
- **Fix: ordering a Comparable object in the REPL with type checking on.** With
  `:typecheck on`, `a < b` on instances of a user class was run by the
  interpreter, which could not call `compare` on a compiled object and ordered
  the objects by their printed form instead. `compare` never ran, so its
  contracts were skipped and the answer could be wrong. It now runs `compare`,
  as it always did with type checking off. The result also shows its type
  (`Boolean true`), like `=` did.
- **Fix: a bare variable name standing alone as a statement typechecks as that
  variable.** `k` on its own line, with `k` an `Integer`, failed with "Method
  not found: call0", and a bare `Function` variable was typed as a call of it,
  though both backends evaluate either as the plain value.
- **Change: the REPL shows the type of every expression result.** With
  `:typecheck on`, only a result whose input ended in a call used to be
  prefixed with its type; now any expression is (`40 + 2` prints `Integer 42`),
  and a detachable type keeps its `?` (`?String nil`). The startup banner no
  longer prints the backend notice.

## 0.5.4 - 2026-09-28

- **New: an attribute can redeclare an inherited query.** A heir may answer an
  inherited zero-argument routine (including a `deferred` one) with a stored
  attribute of the same name and a conforming type. It is desugared into the
  attribute plus a same-named getter (`nex.redeclare`), so dynamic dispatch,
  deferred effecting and inherited postconditions all work through the ordinary
  override machinery. Before, a field implementing a deferred query was a type
  error. A field over a concrete query ran without complaint but gave different
  answers on the two backends, and neither was right.
- **Fix: `result` can no longer be declared.** `let result := ...` inside a
  routine used to hide the return value on the compiled backend, so the
  routine returned the default (`nil`), while the interpreter treated it as an
  assignment and returned the value. Parameters, fields, `across`/`match`/
  object-test/`select` variables named `result` misbehaved the same way. Every
  such declaration is now rejected when the program is parsed, so the error
  appears even in the REPL with type checking off. Assign the return value with
  `result := ...`.
- **Fix: a `let` can no longer hide a field.** `let value := v` in a constructor,
  where `value` is a field, used to leave the field unset on the compiled
  backend (0) while the interpreter assigned it (42). A `let` inside a class's
  routines that reuses the name of a field or constant visible there, own or
  inherited, is now rejected. Parameters and loop/pattern variables are
  unaffected.
- **Fix: an attribute redeclared as a routine is now a type error.** A heir
  routine with the same name as an inherited attribute used to compile silently.
  The compiled backend then read the parent's field while the interpreter called
  the routine. It is now rejected, because the parent's code and contracts would
  keep using the stored value while clients saw the routine. The error suggests
  publishing the value as a query over private storage instead (see "Redeclaring
  queries as attributes" in `docs/md/SYNTAX.md`).
- **Fix: closures sharing a mutated variable on the compiled backend.** Two
  closures that captured the same reassigned local each took their own copy of
  it, so `let total := 0 / let add := fn(x) do total := total + x end / let peek
  := fn(): Integer do result := total end` left `peek` (and later reads of
  `total`) blind to `add`'s writes. The interpreter already got this right. Such
  a local is now boxed, so every closure and the enclosing scope see one value.
  This also fixes the same pattern in a single REPL input wrapped in
  `do ... end`; closures that share state across *separate* REPL inputs are
  still unsupported (see `docs/md/SYNTAX.md`).

## 0.5.3 - 2026-09-27

- **New: `data/Mutex`.** Exclusive, scoped access to a wrapped value across
  tasks, for protecting a whole critical section (several statements against a
  mutable `Array`/`Map`/`Set` or object) where a single `Atomic_*` doesn't fit.
  The wrapped value is reachable only inside a `.use(fn(v) do ... end)`
  callback — there is no `lock`/`unlock`/`get` to forget, mismatch, or leak the
  value through — and the lock is released even when the callback raises.
  Self-reentrancy (nested `use` on the same `Mutex`, same task) raises rather
  than silently succeeding or deadlocking. Built entirely as a `lib/data/`
  library on top of `with "java"` + `java.util.concurrent.locks.ReentrantLock`
  and `private feature` fields — no runtime/typechecker/compiler changes of
  its own. See `docs/ref/data.md`.
- **Fix: explicit `: Void` return type on a method or function.** Declaring a
  return type of `Void` explicitly (rather than omitting it, the usual
  convention) failed both a spurious typecheck ("does not definitely assign
  result on all returning paths") and, once that was worked around, a compiled-
  backend crash ("Unsupported local store type") — both `Void` was never
  exercised as an explicit annotation before. This blocks any callback typed
  `Function(...): Void` that is actually invoked, a common and previously
  broken pattern (confirmed via a small standalone repro on both backends,
  fixed in `typechecker.clj`/`lower.clj`).
- **Fix: redefining a built-in function.** A free function whose name is a
  built-in function's is now a type error. Before, the compiled backend
  silently ignored the definition while the interpreter honoured it (and let it
  hijack library code that calls the built-in).
- **Change: library-support built-ins are now `__`-prefixed** —
  `__byte_array_*`, `__binary_file_*`, `__text_file_*`, `__path_*`, `__regex_*`,
  `__datetime_*`. They back the `lib/` classes (`Byte_Array`, `Path`, `Regex`,
  `Date_Time`, ...); use those instead. The documented built-ins (`print`,
  `http_get`, `json_parse`, ...) are unchanged. The `__` prefix is not
  reserved: your own functions may use it.

## 0.5.2 - 2026-09-26

- **New: fixed-width integer types.** `Byte` (unsigned, `0..255`),
  `Integer16` (`-32768..32767`) and `Integer32` (`-2^31..2^31-1`), for binary
  formats, protocols and interop. Each is a distinct type with no implicit
  conversion to or from `Integer` or one another (the relationship `Integer`
  already has with `Real`):
  - Literals take a suffix: `200u8`, `8080i16`, `-70000i32` (bases and `_` work
    as usual; a leading `-` is part of an `i16`/`i32` literal, so `-5i16` is an
    `Integer16`). An unsuffixed literal is still an `Integer`, so
    `let b: Byte := 200` is a type error; write `200u8`.
  - Convert explicitly with `to_byte()`, `to_integer16()`, `to_integer32()` and
    `to_integer()`; narrowing raises unless the value fits.
  - Arithmetic on them promotes to `Integer`, so it cannot overflow the narrow
    type; comparison and `=` are between two values of the same type.
  - Bitwise methods work on, and wrap to, the type's own width and return the
    same type.
  - A value keeps its type inside `Any`, so `type_of`, `type_is` and `convert`
    see `Byte`, `Integer16` or `Integer32`.

  See `docs/ref/scalar-types.md`.
- **New: `Integer64`**, an alias for `Integer` (which is already 64-bit), so
  the family reads `Integer16` / `Integer32` / `Integer64`.
- **New: `create String.from_bytes(bytes)`** decodes an `Array[Byte]` as UTF-8,
  the inverse of `to_bytes()`. Invalid UTF-8 raises instead of being replaced.
  `create` now accepts the `String` keyword as a class name for this.
- **New: `data/Byte_Array`**, a fixed-size mutable byte sequence stored in a
  real Java `byte[]` (`intern data/Byte_Array`): `make`, `from_array`,
  `from_slice`, `from_concat`, `from_java`, `length`, `get`, `set`, `fill`,
  `copy`, `concat`, `copy_into`, `slice`, `index_of`, `contains`, `to_array`,
  `to_hex`, `to_utf8_string`, `cursor` (so `across` works, yielding `Byte`s),
  `equals`/`hash` by contents, `compare` (lexicographic and unsigned; the class
  is `Comparable`, so `<` and `sort` work), and `to_java`, which hands the live
  `byte[]` to `with "java"` code (no `ByteArrayOutputStream` bridge is needed
  for APIs like `MessageDigest.digest`). The interface is unsigned (`Byte`,
  `0..255`) over Java's signed storage.
- **Changed: `String.to_bytes()` returns `Array[Byte]`** instead of
  `Array[Integer]`, and `Binary_File` (`read`, `read_all`, `write`) and the
  `binary_file_*` builtins use `Array[Byte]` too. **Migration:** code that
  annotated the result of `to_bytes()` or a binary read as `Array[Integer]`
  must use `Array[Byte]` (or drop the annotation), and `Binary_File.write` no
  longer accepts an integer-literal array such as `[65, 66]`; pass
  `"AB".to_bytes()` or `[65u8, 66u8]`. Also, `Byte`, `Integer16`, `Integer32`
  and `Integer64` are now names in the standard environment: a program that
  declares its own class with one of those names will clash with them.
- **Changed: `across` over a class that defines `cursor()`** now types its
  items from the `item` method of the cursor class it returns, instead of
  `Any`, when that cursor class is a plain (non-generic) class whose `item`
  has a concrete return type. Generic cursors (`cursor(): Stack_Cursor[G]`) and
  cursors returned as `Cursor` still yield `Any`. Code that narrowed such an
  item with `convert` keeps working.
- **Changed: the REPL shows a class instance through its `to_string`.** A
  result that is an instance of a class (or a collection of them) now renders
  with the class's own `to_string`, the way `print` does, instead of
  `#<Class object>` or, for a variable read back in a later cell, Clojure's raw
  `#object[nex.repl.Foo_0002 ...]`. A class with no `to_string` shows
  `#<Foo object>` in both cases.
- **Fixed: the REPL waited for more input after `x.from(...)`.** Its
  multi-line detection counted every `from` (and other block keywords) as an
  opened block, including one used as a member name after a `.`, so a typo such
  as `create Byte_Array.from([1u8])` showed the `...` prompt instead of
  reporting the syntax error. A keyword right after a `.` no longer counts.
- **Fixed:** `binary_file_write` rejected bytes above 127 (`200` raised
  "Value out of range for byte").
- Documentation: the syntax reference, the language reference, the book and
  the Definition of Nex describe the new types, literals and `Byte_Array`.

## 0.5.1 - 2026-09-25

- **New: `rescue` on loops and `spawn`.** The `from ... until`, `repeat`,
  `across` and `spawn do ... end` forms now accept an optional trailing
  `rescue` clause, with the same semantics as a method-level `rescue`: if
  the body raises, the clause runs, and `retry` re-runs just the loop body
  (not the loop's initialization, condition, or counter/cursor
  bookkeeping). If the clause completes without `retry`, the loop
  terminates. This is pure syntactic sugar over the existing scoped-block
  rescue machinery, so it behaves identically on the interpreter and the
  JVM backend.

- **Changed: iterating a `Map` yields `Map_Entry[K, V]`** instead of an
  untyped `Array[Any]` pair. This applies to `across` over a map and to
  `MapCursor.item()`. A `Map_Entry` exposes `key`, `value`, `to_string`
  and `equals`; `get(0)`/`get(1)` still work for pair-style access in
  existing code, but `entry.key`/`entry.value` are preferred and are now
  properly typed. Code that treated the item as an `Array` (for example
  `.length` or other `Array` methods) must be updated.

- **Fixed: constants can now reference user-defined functions.** A
  constant whose initializer calls a top-level function (or mentions
  another class) previously depended on declaration order and could fail
  to typecheck; classes are now ordered by their constant-value
  dependencies before checking.

- **Fixed: nested closure capture.** Closures nested inside other closures
  now correctly capture `this` and enclosing variables through every
  level of nesting, and self-recursive and mutually recursive closures
  compile correctly. Also improved a typechecker error message that
  pointed at the wrong construct for these cases.

- Documentation: added a `Map_Entry` reference section and updated the
  `Map`/cursor signatures and the syntax reference.

## 0.5.0 - 2026-09-18

- **New: namespaces.** Multi-file Nex projects can now organize code into
  namespaces/packages, with qualified names (`finance.Account`), aliasing,
  and `intern ... as ...` across files, including nested interns and
  duplicate-interned-function detection.

- **New: `super` as a general expression**, not just a call prefix. Beyond
  `super.method(...)`, `super` can now appear as an ordinary expression —
  enabling `super.new(...)` with multiple arguments delegating to a parent
  constructor, and qualified `super`/ancestor lookups deeper in a
  hierarchy.

- **Fixed: field-assignment is now consistently confined to the field's
  declaring class, no matter which spelling reaches it.** `this.f := v`,
  `super.f := v`, an explicit ancestor `B.f := v`, an arbitrary object
  expression `e.f := v`, and the bare receiver-less `f := v` are all
  elaborated by the same rule and all rejected with "Cannot assign to
  field ... outside of class ..." unless the code performing the write
  belongs to the field's own declaring class — closing a gap where some of
  these spellings previously let a subclass reach through and mutate a
  field only its declaring class was meant to touch.

- **New: `Integer.to_string` accepts a base**, for non-decimal output.

- Typechecker fixes: generic type-parameter inference and codegen gaps for
  functions taking a `Function` parameter, subclass type-checking inside
  generic functions, sealed-hierarchy exhaustiveness through a qualified
  `inherit`, sibling closures sharing a mutated captured variable, self-
  referential closures, mutual recursion via `let`-bound functions,
  shadowed-closure rejection and recursive-closure inference, loop
  typechecking, global-declaration ordering/watermarking, chained `?`
  parsing and chained function/feature-call parsing, `Comparable`
  conflicts, and REPL class redefinition — plus a number of error-message
  accuracy fixes.

- JVM backend fixes: nested `rescue` blocks, a `String.getBytes` bytecode
  issue, a `Real` slot-sizing bug, and jar packaging.

- Fixed `Set[T]`'s documented time complexities for its set operations.

## 0.4.0 - 2026-08-24

- **Breaking: `Any` now requires an explicit `convert` to narrow into a
  concrete type, everywhere a class downcast already did.** Assigning an
  `Any`-typed value to a concrete-typed `let`/variable/field, passing one as
  a concrete-typed argument (to a user method, constructor, or free
  function — and to the concrete-typed builtins that check their own
  arguments outside the central call-signature path, e.g. `Array.sort`'s
  comparator, `sleep`, `Process.command`, `Channel.send`/`receive`,
  `Min_Heap.from_comparator`, the `Atomic_*.make`/`Atomic_Reference.make`
  family, the HTTP handler-registration builtins), and placing one as an
  element/key/value inside an array/map/set literal with a concrete element
  type, are all now a compile-time error unless the value has first been
  narrowed with `convert ... to name: Type then ... end`:

  ```nex
  function total_amount(node: Map[String, Any]): Real do
    result := node.get("amount")   -- error: Cannot assign Any to result of
                                    -- type Real without narrowing it first.
  end
  ```

  Previously only a class downcast (`let b: B := an_instance_of_a`) was
  held to this discipline — `Any` was silently exempted everywhere else,
  so a value that started as `Any` (typically from a `Map[String, Any]` or
  similar loosely-typed boundary) could flow into a concrete-typed slot
  with no narrowing and no compile-time signal, only a runtime `ClassCastException`
  or silently wrong behavior much later. `convert`, generic type parameters,
  and code inside a `with "java" do ... end` block remain exempt, since a
  generic parameter isn't really `Any` and the Java-interop escape hatch is
  documented as dynamically typed by design. Fixing several real,
  previously-unnoticed instances of this gap in the standard library and
  example programs (`lib/io/directory.nex`, `lib/io/path.nex`, and two
  `contracts_at_work`/`tight_core_open_edge` example projects) surfaced two
  independent typechecker bugs along the way: an anonymous function's type
  erased to a bare `"Function"` (losing its own parameter/return types and
  any generic parameters it carried) instead of a structural type, and a
  spurious "Could not infer generic type parameter" when a value's type was
  already the very generic name a parameter was trying to resolve.

- **Breaking: an empty array/map/set literal (`[]`, `{}`, `set{}`) is now
  typed `Array[Any]`/`Map[Any, Any]`/`Set[Any]`, not a special wildcard
  sentinel type compatible with any concrete element type.** The old
  sentinel types (`__EmptyArrayElement` and friends) let an empty literal
  silently unify with whatever concrete element type the context expected,
  which is no longer how `Any` behaves now that assigning it into a
  concrete slot requires `convert` (see above) — so an empty literal now
  needs the same explicit type annotation any other `Any`-typed value would
  (`let xs: Array[Integer] := []`), or a `convert`.

- **New: `Set[T]` gained mutating `add`/`remove` methods**, alongside the
  set operations (`union`, `intersection`, `difference`, ...) it already
  had. Implemented on both backends. See `docs/ref/collection-types.md`.

- **Fixed: a `Void`-returning call used as a value** (a print/call
  argument, a `let`/assignment source, an operand — anywhere but a bare
  statement) **used to pass typechecking and then crash the compiled
  backend outright** instead of failing with a clear message, because
  several JVM emission paths for builtin mutators (`Array.add`/`add_at`/
  `put`/`remove`, `Map.put`/`remove`) and for task/channel calls reported
  their Nex-level `Void` return type as the literal JVM stack effect, even
  though the underlying bytecode always leaves a real value on the stack.
  `check-expression` now uniformly rejects a genuine `Void` sub-expression
  used as a value (`"Cannot use a Void expression as a value"`), and the
  affected emission paths now report the real `Object` stack type instead
  of a lying `:void` — closing off both the false-negative compile and the
  underlying stack-imbalance bug (`ArrayIndexOutOfBoundsException`/
  `NegativeArraySizeException` from ASM's `Frame.merge`) that a `Void` call
  in expression position could otherwise trigger.

- **Fixed: `Map.get` on a missing key returned `nil` on the compiled
  backend instead of raising, unlike the interpreter.** It now raises the
  same `has_key` precondition violation both backends use for a missing-key
  read; use `try_get(key, default)` for a non-raising lookup.

- **Fixed: `let alias := existing_map_or_set` didn't share the underlying
  Map/Set on the compiled backend for a top-level (global) binding** —
  mutating through `alias` left the original untouched, even though the
  same code worked correctly for a local variable, a field, or a function
  parameter. The top-level write path always rebuilt a fresh native
  collection from the portable representation regardless of whether the
  source was already the right type; it now skips that rebuild when the
  types already match, mirroring the guard local writes already had.

- **Fixed: a variable declared with an explicit `Function(...)` signature**
  (e.g. `let f: Function(Dog): String := ...`) **had its call-site
  arguments checked against a generic, all-`Any` builtin dispatch
  signature instead of its own declared parameter types**, so a
  type-mismatched or wrong-arity call through such a variable went
  unnoticed at compile time. Call sites now check against the variable's
  own declared signature when one is available.

- **Fixed: an anonymous function reassigned to an already-declared variable
  with a plain `x := fn(...)` (rather than declared with `let x: Type :=
  fn(...)`) didn't have its parameter/return types inferred from `x`'s
  declared type**, unlike the `let`-declared case. Declared types are now
  tracked across a statement sequence (seeded from a function/method/
  constructor's own parameters too) so a later bare reassignment can still
  recover them.

- **Fixed: an ASM bytecode-verification crash when two different
  compiler-generated anonymous-function classes merged into one
  `Function`-typed local at a control-flow join** (e.g. an `if`/`else`
  assigning different `fn(...)` literals to the same variable). ASM's
  default common-superclass resolution for `COMPUTE_FRAMES` reflects on
  `Class/forName`, which cannot resolve a class this same compilation is
  still emitting bytecode for. The class writer now first consults a table
  of the classes this compilation unit itself generates before falling
  back to ASM's reflection-based default.

- **Fixed: a compile-time failure inside a sub-expression (not a whole
  statement) reported no source location**, unlike a statement-level
  failure, because only statement-level IR nodes were tagged with
  `:dbg/line`/`:dbg/col`. Every expression-level IR node is now tagged the
  same way, so an emit-time failure anywhere inside an expression (e.g.
  "Unsupported binary opcode emission") can report "At line N, column C"
  like other diagnostics.

- **REPL: three fixes.** A comment-only or otherwise empty input cell no
  longer prints a "falling back to the interpreter" warning — it's a
  silent no-op, since there's nothing there to run on either backend.
  Re-`intern`ing a module already brought into scope earlier in the
  session (directly, or transitively through a different `intern`) no
  longer looks like a name collision against the session's own compiled
  classes and wrongly declines the cell — a module's classes/functions
  never change within a session, so re-interning it is just an idempotent
  no-op. And routine compiled-backend fallback detail (which construct
  wasn't supported, and why) is now logged to `~/.nex/repl.log` instead of
  printing a "Warning: ..." into the session on every occurrence; a cell
  that *defines* a class or function still prints the warning immediately
  in addition to logging, since that has lasting, session-wide
  consequences a quieter log entry could too easily be missed.

- **Breaking: a `match`/`case` clause drops its leading keyword, and a
  `match` clause body is now exactly one statement.** `when` was never load-
  bearing for `match` the way it is for `select`: a `select` clause's header
  is an arbitrary `expression`, indistinguishable from an ordinary statement
  without a keyword to mark where it starts, but a `match` clause's header is
  a `typeName` pattern (a bare `Ok`, `Placed(id, total)`, ...), which cannot
  be confused with a statement — exactly like `case`'s literal clause headers,
  which have never carried a keyword. What *was* load-bearing was the clause
  body being an open `block` (zero or more statements) with no
  self-terminator, so the parser needed `when` to see where one clause's body
  ended and the next began. The fix pairs dropping `when` with narrowing a
  `match` clause's body to a single `statement` — matching `caseClause`,
  which has always been `stmt`-bodied — recovering multi-statement arms with
  `do ... end`:

  ```nex
  match r of
    Ok as ok then print(ok.value)
    Err as err then
      do
        log(err.msg)
        raise err
      end
  end
  ```

  `select`'s clauses are unaffected and still require `when`. See
  `docs/proposals/richer-patterns.md` and `grammar/nexlang.g4`
  `matchClause`/`caseClause`.

## 0.3.6 - 2026-08-15

- **New: `data/Sexpr`, a minimal s-expression parser and serializer,
  written in pure Nex.** `intern data/Sexpr` brings a `union Sexpr` AST
  (`Symbol`, `Int`, `Float`, `Str`, `List(items: Array[Sexpr])`) and
  `parse_sexpr_text(text): Sexpr` / `sexpr_to_string(e): String` into scope.
  The parser is a hand-rolled character-cursor recursive descent over the
  input string — no runtime parsing primitive, and no `text/Regex` either,
  unlike the tokenizer in `examples/contracts_at_work/04_expr_interpreter`.
  See `docs/ref/data.md`.

- **Fixed: a compiled function or method with no declared return type
  (`Void`) was internally typed as `Any` instead of `Void`, with two
  compounding consequences.** First, when such a call was the last
  statement of a *different*, value-returning routine that had already
  assigned `result` earlier in its body, the lowerer's "a bare trailing
  expression implicitly becomes `result`" sugar — which never checked
  whether `result` was already assigned — reinterpreted the call as the
  real return value, silently discarding the correct one:

  ```nex
  function p(): Any do
    result := 100
    print("done")
  end

  function ff(x: Integer): Integer do
    result := x + 1
    p()
  end

  print(ff(10))   -- was 100, now 11
  ```

  Second, once `Void` was correctly inferred, the same unguarded sugar
  meant a *bare* `Void` call in that trailing position compiled to a
  corrupted return (`nil`) instead of leaving the real `result` alone. The
  sugar now checks whether `result` was already assigned anywhere earlier
  in the body before treating a trailing statement as an implicit return.

- **Fixed: three JVM-backend call-emission paths — instance/self method
  calls, top-level free-function calls, and Java-superclass calls — could
  leak an extra value onto the operand stack whenever a genuinely
  `Void`-returning call was used as a bare statement**, eventually
  crashing bytecode verification (`ArrayIndexOutOfBoundsException` in
  ASM's `Frame.merge`) on any function whose control flow (typically a
  loop) accumulated enough of the leak. Root cause: these calling
  conventions always push a boxed value onto the stack (`null` for a
  `Void` call, per Nex's own internal representation), but the emitter
  reported the Nex-level `:void` type upward regardless — so a
  statement-position pop, seeing `:void`, skipped popping a value that was
  in fact sitting on the stack. All three now report the real stack
  effect; only the Java-superclass path was purely a latent risk (its Nex
  type is currently always `Any`, never `Void`) rather than a live bug.

- **Fixed: an inherited-but-not-overridden method whose declared return
  type is `Void` crashed with "Unsupported local store type" the first
  time a subclass compiled a forwarding call to it.** The compiler's
  auto-generated delegation method (the shim a subclass gets for a parent
  method it doesn't override) branched on an always-truthy defaulted
  return type instead of the method's actual declared one, so it always
  tried to capture the call's result into a local and return it — which
  cannot work for a genuinely `Void` method once `Void` is correctly
  inferred (see above). It now checks the method's real declared return
  type, matching the same check `lower-function` already used for
  ordinary (non-delegated) methods.

## 0.3.5 - 2026-08-14

- **New: a constructor may delegate to another constructor of the same class
  with `this.ctor(...)`**, so shared initialization lives in one place
  instead of being duplicated across every constructor:
  `default do this.make(0) end`. Reaches only a constructor declared
  directly on the same class (never an inherited one — use `super.ctor(...)`
  or `ParentClass.ctor(...)` for that, as before). Implemented on both
  backends: the compiled backend invokes the target constructor directly on
  `this` (no `_parent_X` composition field to step through, and no generic
  type-argument translation, since the callee is the exact same — possibly
  generic — class as the caller); the interpreter reuses its existing
  parent-constructor dispatch machinery with the current class standing in
  for "parent". The existing void-safety check (every constructor must
  initialize all attachable fields) now recognizes that a constructor whose
  only initialization is a `this.ctor(...)` delegation still definitely
  initializes those fields, resolved transitively through chained
  delegations. See `docs/md/SYNTAX.md`.

- **New: an anonymous function's parameter and return types can be inferred
  from a target `Function(...)` type**, instead of always being spelled out
  on `fn` itself: `let is_big: Function(Box): Boolean := fn(b) do result :=
  b.v > 10 end`. Types are filled in positionally from the target wherever
  one is available at the point the literal appears — currently a typed
  `let`'s own declared type. Individual parameters may still be annotated
  explicitly and mixed with inferred ones. With no target type available,
  omitted parameter types are a clear compile-time error rather than a
  silent fallback (see the related fix below) — the same applies to a
  return type an inferred body needs (e.g. one that assigns `result`).
  Function-type parameter names have always been optional
  (`Function(Box): Boolean` needs no `b:`); this pairs with that. See
  `docs/md/SYNTAX.md`.

- **Fixed: an omitted parameter type on a method, constructor, or free
  function silently defaulted to `Any` instead of being rejected.** This was
  dead, untested legacy behavior — every real declaration in the language
  always specifies its parameter types — that also stood in the way of the
  anonymous-function inference above (an unannotated `fn` parameter needs to
  mean "infer this", not "this is Any"). An omitted type is now a
  compile-time error everywhere except an anonymous function with an
  inferrable target type.

- **Fixed: passing a free function by name where a `Function(...)`-typed
  value was expected** (e.g. `filter_items(is_rare_or_legendary)`, passing
  a `function`-declared routine rather than an `fn(...)` literal) failed
  typechecking with a confusing "Expected Function(...), got
  X_Function" — the typechecker never recognized a free function's
  generated wrapper class as compatible with a structural `Function(...)`
  target. Fixing that surfaced a second, deeper bug on the compiled
  backend: even once accepted by the typechecker, lowering had no code path
  to produce an actual value for a bare free-function-name reference, and
  silently lowered it to a null read — passing typechecking, then crashing
  at the first call with "Cannot invoke Void as a function". Fixed by
  teaching the compiled backend to resolve such a reference through the
  runtime's existing function-by-name registry (already used to let
  deoptimized closures call back into compiled top-level functions),
  instead of leaving the reference unresolved.

- **Fixed: a builtin scalar method (e.g. `.round`) called directly on a
  parenthesized expression that itself calls another method implicitly on
  `this`** (e.g. `(stats.value * rarity_multiplier).round` inside a method
  that reads `rarity_multiplier` as a bare identifier) failed lowering with
  an opaque "Unable to infer expression type during lowering", even though
  the equivalent `let r := (...); r.round` worked. Root cause: resolving a
  builtin scalar method's return type falls back to a self-contained
  typecheck of just that sub-expression, which wasn't seeded with the
  enclosing class context a bare implicit-`this` call needs to resolve.

- **Fixed: an undefined type named only in an anonymous function's parameter
  or return-type annotation** (`fn(item: Typo): Boolean do ... end`) wasn't
  caught by the dedicated undefined-type check that covers every other
  declaration position (fields, method/constructor parameters, return
  types, typed `let`s). It silently resolved as `Any` instead, and the
  first field access it enabled failed later with a confusing "Undefined
  field ... on Any" pointing at the wrong place instead of naming the real
  typo.

- **Fixed (Emacs mode): `ensure` was indented one level too deep when the
  method body's last statement before it was shaped like a bare,
  receiverless call** (e.g. `print()`), which the indentation logic
  couldn't distinguish from a parameterless method signature — both match
  the same regexp. The backward scan now also checks that a candidate
  signature line is genuinely followed by `do`/`require`, which a body
  statement never is.

## 0.3.4 - 2026-08-14

- **New: object-test syntax `?<expr> as <name>` for narrowing detachable
  (`?T`) values.** `if ?age as a then ... end` binds `a` to `age`'s attached
  value when `age` isn't `nil`. Unlike `x /= nil`, `<expr>` isn't limited to
  a bare identifier — `?p.age as a` and `?p?.age as a` narrow a dotted or
  safe-navigated chain directly — and `and`-chains of these guards narrow
  each conjunct in turn (`?p.age as a and ?q.age as b`). Supported on both
  the tree-walking interpreter and the JVM backend (the REPL falls back to
  the interpreter for it, with a warning). See `docs/md/SYNTAX.md`. Also
  fixes a related pre-existing bug: arithmetic on a value narrowed by the
  older `x /= nil` check (e.g. `age + 1` inside `if age /= nil then`) could
  fail typechecking even though comparisons on the same narrowed value
  worked — both now behave consistently.

- **New: `Process` can spawn and control child OS processes.**
  `create Process.command("ls -lat")` (shell-word split) or
  `create Process.command("ls", ["-lat"])` (explicit argv) build a child
  process that isn't started until `start()` is called, so
  `set_working_directory`/`set_redirect_error_to_output`/`setenv` can
  configure it first. Once started, a child exposes `is_alive`/`pid`,
  `wait`/`wait(timeout_ms)`/`exit_code`, `terminate`/`kill`, and
  line-oriented reads/writes on its stdin/stdout/stderr
  (`read_line`/`read_all`/`write`/`write_line`/`close_stdin`, plus
  `read_error_line`/`read_error_all`). `create Process`/`create
  Process.self` keep referring to the running Nex program itself, as
  before — `getenv`/`setenv`/`command_line` now also work meaningfully on
  a child (its own configured environment and launch argv). Every
  child-only method raises if called on the self process or before/after
  the wrong point in the child's lifecycle. See `docs/ref/system-classes.md`.

- **Fixed: `print`, `.to_string()`, and string concatenation (`"..." +
  collection`) ignored a class's `to_string` override for objects nested
  inside an `Array`/`Map`/`Set`.** A top-level object already honored the
  override; the same object nested inside a collection fell back to the
  generic `#<ClassName object>` placeholder on the interpreter, or leaked
  raw JVM identity (`#object[nex.file.x.Pt 0x14b620e5 "...@d79011a6"]`) on
  the compiled backend. All three entry points, on both backends, now
  recurse into nested collections and call the element's own `to_string`.

- **Fixed: a capture two or more closures deep never reached the
  innermost one on the compiled backend.** Only names a closure referenced
  directly were treated as captures; a name only needed by a closure
  nested inside *it* wasn't propagated outward, so the enclosing closure
  compiled as if it captured nothing and constructing the nested closure
  crashed with an unresolved name. Capture lists now propagate
  transitively through every enclosing scope. Fixes a related crash: a
  rebuilt deopt context merged its class table into a plain Java
  `HashMap`, which isn't a Clojure `Associative` — the first nested
  closure registered against it after a deopt threw a
  `ClassCastException`; it's now merged into the existing (Clojure) map
  instead.

- **Fixed: a `deferred` class's own routine calling a sibling deferred
  feature without `this.` (e.g. `helper()` instead of `this.helper()`)
  crashed at runtime on the compiled backend**, because such a call still
  tried to link directly against a method body that doesn't exist on that
  class. It now dispatches the same way an explicit `this.` call to an
  overridden method already did — through the object's outer/reflection
  bridge — so both call spellings behave identically.

## 0.3.3 - 2026-08-07

- **New: a Nex class can `inherit` a Java interface or a concrete Java
  class, not just another Nex class.** Inheriting an imported interface
  (`Runnable`, `Comparator`, `ActionListener`, ...) makes the class a real
  instance of it — a Java API that calls back through the interface (a
  `Thread`, `Collections.sort`, a Swing listener) reaches the Nex method
  directly. Inheriting a concrete Java class (`Thread`, `Exception`, ...)
  is compiled-backend only: the first statement of each constructor must be
  `super.new(args)` (or may be omitted if the Java class has a public
  no-arg constructor), matching one of the Java class's public constructors
  by arity, and every abstract method the Java type declares must be
  provided, checked by name and arity — the same precision Phase 1 already
  used for interfaces. Extending two Java classes at once, or a Java class
  together with a Nex one, is rejected at typecheck time (the JVM allows
  only one concrete superclass). Static members of an imported Java class
  (`Math.PI`, `Collections.sort(...)`) also now resolve correctly on the
  compiled backend, including when reached off a class that is only an
  interop placeholder.

  Along the way: a field typed with an imported Java type failed to compile
  on the JVM backend, and the interpreter's `java.lang.reflect.Proxy`
  bridge for interface dispatch lost mutable state across calls — both
  fixed.

- **New: `nex`'s `--classpath` and `--skip-contracts` flags.**
  `--classpath a.jar:b.jar` (colon-separated, matching `java -cp`) puts
  extra jars/dirs on the classpath for `nex app.nex` and
  `nex compile jvm app.nex` alike — compiling also shades them into the
  output jar. `--skip-contracts` lowers `require`/`ensure`/`invariant`
  checks (class and loop invariants) to no-ops for a trusted,
  perf-critical release build; bare `assert` always runs regardless, since
  there is no mode that strips it.

- **New: the `exit(status)` builtin.** Terminates the process immediately
  with the given exit status, equivalent to Java's `System.exit(status)`.
  Does not return. Available on both backends.

- **Fixed: a value stored into a compiled-native `Array`/`Map`/`Set` while
  statically typed `Any` could keep its interpreter-only representation
  instead of being converted to the compiled backend's own collection
  type.** An element read out of an `Array[Any]`, or a `Map` produced by
  `data/Json`'s `parse`, could be written into a literal, or passed to
  `add`/`add_at`/`set`/`put`, without running through the conversion every
  other storage path already applied — so a later method call on it
  (`.get()`, etc.) crashed on the compiled backend even though the same
  value worked fine as a plain local. Conversion now runs unconditionally
  at every point a boxed value is written into a compiled collection.

- **Fixed: `Server_Socket.accept()` was unusable on the compiled backend
  for any accepted connection**, traced to a missing runtime binding in
  `Tcp_Socket.from_socket`. It now works end-to-end.

- **Fixed: a `spawn` block or anonymous-function body inside an instance
  method couldn't call `this.method(...)`, a bare inherited method or
  field, or mutate object state through a captured `this` or other
  captured object, on the compiled backend.** All of these now work,
  removing the need to hoist such code out to free functions with
  manually captured locals.

- **Fixed: `Process.command_line()` didn't return the program's real
  command-line arguments on either backend.** A program's own `argv` —
  everything after the file name on the `nex` command line, distinct from
  `nex`'s own flags like `--interpret` — is now threaded through to both
  the interpreter and the compiled backend (including a jar run directly
  with `java -jar`), on both the in-process eval path and a standalone
  jar's own `main`.

- **Fixed: a `spawn` block's synthesized wrapper closure could collide,
  by class name, with an unrelated source-level `fn(...) do ... end`
  closure.** Both were generated as `AnonymousFunction_N` from two
  independent counters; whenever the counters reached the same `N`, the
  compiler's name-keyed table of anonymous class defs silently kept only
  one of the two, and calling the other crashed at runtime with an opaque
  "Method not found" error. `spawn`-generated wrappers now use a distinct
  `AnonymousSpawn_N` prefix.

- **Fixed: `super.method(...)`, `super.field`, and a `super` constructor
  call could type-check against the wrong target.** The generic call-
  resolution path walked the whole ancestor chain looking for any
  matching-arity member — constructors included — so an invalid `super`
  call (wrong arity, or naming a constructor only some ancestor happens to
  have) could pass type-checking and then crash lowering with an opaque
  internal error instead of a real type error. `super` now resolves
  through a dedicated path that mirrors lowering's actual semantics: the
  immediate parent's own feature methods and constructor only, never an
  ancestor further up, and never a fallback to the `Any` protocol.

- **Fixed: a `when ... then ... else ... end` expression's type inference
  couldn't see a bare field reference (`total_seconds` meaning
  `this.total_seconds`) in its condition or either branch.** It fell
  through to a generic fallback with no current-class context, so
  inference silently failed wherever a `when` expression relied on it.
  `when` now has its own inference path, mirroring how `if` already
  resolves its own branch environments.

- **Fixed: `==` and `!=` weren't recognized as relational operators by the
  compiled REPL's fast-path evaluator**, alongside the `=`/`/=` spellings
  it already handled.

## 0.3.2 - 2026-07-31

- **New: the `assert` statement.** `require`, `ensure`, and `invariant` state
  what holds at a routine's boundaries or around a loop; `assert` states what
  holds at one point *inside* a body, which no other clause could express.
  It takes either a named assertion in the same form as the other clauses —
  `assert non_empty: items.length > 0` — or a bare expression, `assert i < n`,
  whose failure reports the source line instead of a name. Several named
  assertions may sit under one `assert`, as with `require`. A failure raises the
  same contract violation the other clauses raise; assertions always run, and
  there is no mode that strips them. Both backends support it.

  `assert` is now a reserved word and can no longer be used as an identifier.

- **New: `super` is a proper keyword with its own, consistent semantics.**
  `super.method(...)`, `super.make(...)`, and `super.field := value` now
  resolve to the current class's one direct parent — non-virtual dispatch to
  the parent's own implementation, not whatever overrides it — the same way on
  both the interpreter and the compiler. Previously `super` was just an
  ordinary identifier that happened to spell "super"; consequently
  `super.field := value` was rejected unconditionally by the compiler, and the
  two backends could disagree on `super.method(...)` in ways nothing surfaced.
  Using `super` outside a method/constructor body, on a class with no parent,
  or on a class with more than one direct parent (ambiguous — call the
  intended parent by name instead, e.g. `Flyable.fly()`) is now a clear error
  on both backends.

  `super` is now a reserved word, alongside `this`.

- **Fixed: a generic method call on an unconstrained generic-typed receiver
  failed to compile.** `first.to_string()` on a `first: F` parameter of
  `Pair[F, S]` threw "Unsupported target call expression for lowering" — the
  compiler's `to_string`/`equals` fallback only recognised a receiver with a
  known class, not a bare generic parameter, even though the typechecker
  already allows the same call through the `Any` protocol. It now compiles.

- **Fixed: `retry`/`rescue` inside a free function saw `nil` instead of the
  real exception.** A free function invoked through the compiled REPL's
  reflection path wraps whatever it throws in `InvocationTargetException`;
  a `rescue` block reading the caught value directly saw that wrapper instead
  of the underlying contract violation or `raise`d value. The wrapper is now
  unwrapped down to the real cause before `rescue`/`retry` inspect it, as it
  already was for exceptions crossing other reflection boundaries.

- **Changed: `where` is now a soft keyword, matched the same way as `alias`.**
  Previously `where` was a reserved lexer token, whitelisted back in only for
  member access (`.where`) — so `let where := 5` and a field or method named
  `where` failed to parse even though the docs claimed `where` "stays available
  as an ordinary name." `where` is now recognised as a plain identifier
  everywhere, with the spelling checked only where it means something —
  immediately after `declare type id = ty` — the same pattern `alias` already
  used. A misspelling there (`whree`) is now reported by name instead of a bare
  parse error. `union` is unchanged: it remains usable only as a member name
  (`Set.union`), since no declaration rule accepts it in place of an
  identifier — unlike `where`, `union` was never free to redeclare, so nothing
  regresses.

- **Fixed: the REPL's compiled-backend fallback now recovers from a linking
  failure and reports it clearly.** A cell whose generated bytecode only fails
  to link the first time it actually runs (a `LinkageError`, surfaced through
  `InvocationTargetException`/`ExceptionInInitializerError` wrappers) used to
  either crash the REPL or silently fall back with an unhelpful decline
  reason. It now always re-runs on the tree-walking interpreter, and the
  fallback warning names the real cause.

- **Fixed: a `with "java"` block routed real Java method calls on an `Any`
  receiver into Nex's fixed Any-protocol dispatch table.** Because every
  interop value has the static type `Any`, a call like `builder.append(s)` on
  an `Any` holding a live `java.lang.StringBuilder` was mistaken for one of
  the handful of Any-protocol methods (`to_string`, `equals`, `length`, …) and
  crashed with an unbound-Var error at runtime instead of reaching the actual
  Java method. Inside a `with "java"` block, a method name outside that fixed
  set on an `Any` receiver is now always treated as host interop.

## 0.3.1 - 2026-07-24

- **New: top-level globals are readable from functions and classes.** A value
  bound by a top-level `let` can now be read inside any free function or class
  routine, not only from the top-level statements that follow it. Globals are
  read-only from this static world — assigning to one from a function or class
  body is a compile-time error — and a def-before-use rule rejects a program that
  could read a global before its `let` has run: every global a body reads must be
  initialized before the first top-level call into user code. Both backends
  support it; see the manual, §7.4.

- **Fixed: a chained method call on a global receiver failed to compile.** A body
  that read a global and then called through it more than once — for example
  `con.read_line.to_integer` — aborted with an "Unable to infer expression type
  during lowering" internal error. The compiler's fallback type inference now
  sees globals, so the whole chain resolves.

- **Fixed: a refinement type declared on an earlier REPL line is now enforced.**
  A `declare type Quantity = Integer where n: n > 0` on one line followed by
  `let q: Quantity := -1` on a later line silently accepted the invalid value:
  the narrowing check is injected at parse time, which saw only the current
  line's declarations. The REPL now re-applies refinement checks for types
  declared on earlier lines. In a script, where the whole program is one parse
  unit, this already worked.

- **Fixed: `a - 100` now parses as a subtraction.** Because `-` is the only
  binary operator with a prefix (unary) form, `a - 100` used to split into two
  statements — a parameterless call `a`, then a separate `-100` — while `a + 10`
  and the rest parsed as one expression. A bare identifier no longer stands as a
  statement-level call when a `-` follows: it is one subtraction, at the REPL and
  in scripts. To call a parameterless routine and then negate, write `a()` or
  `(a)`.

## 0.3.0 - 2026-07-23

- **New: class constants** — a feature written `NAME = expression`, with an
  initializer and no constructor, is a class-level constant shared by every
  instance and read through the class name (`Screen.WIDTH`). The initializer is
  any expression, not only a scalar, and it is **interned**: evaluated once for
  the whole run, so `Origin.POINT == Origin.POINT` holds by identity. A constant
  may reference an earlier constant of the same class or an inherited one; a
  forward or cyclic reference is a compile-time error.

- **New: `enum union`** — when every variant of a `union` is payload-free,
  prefixing the declaration with `enum` makes it an enumeration:

  ```nex
  enum union Color
    Red
    Green
    Blue
  end
  ```

  On top of the plain `union` desugaring (a sealed hierarchy plus `match`
  exhaustiveness), `enum` adds three things: members are interned constants on
  the type, so `Color.Red == Color.Red` holds with no allocation per use; members
  inherit `Comparable` and order by declaration order (`Color.Red < Color.Green`);
  and `Color.values` is an `Array[Color]` of every member in declaration order,
  each with an `ordinal`.

- **New: the `Any` protocol works end to end on the JVM.** Overriding
  `to_string`, `equals`, or `clone` on a user class now takes effect in compiled
  code — the lowerer routes to state-aware runtime helpers when the receiver's
  class declares none, and to the override when it does. `Set` and `Map` honour
  `equals`/`hash` overrides on the JVM with exact interpreter parity, so an
  object used as a key behaves the same on both backends.

- **Fixed: a `declare type` alias in a runtime type test never matched.**
  `convert` — and the `field: Type` patterns that desugar to it — tests a runtime
  type, and an alias names none, so the test silently always failed:

  ```nex
  declare type Count = Integer
  let x: Any := 5
  if convert x to y: Count then ... else ... end   -- always took the else
  ```

  Nothing warned: the checker sees `Count` as related to the value's type and
  accepts it. Aliases are now resolved to the type they name before either
  backend sees the convert.

  A **refinement** (`= Integer where n: n > 0`) cannot be resolved that way — its
  predicate is erased, so a test against it could only check `Integer` and would
  match values the refinement excludes. Rather than silently weaken it, a
  refinement in a type-test position is now rejected, with an error naming the
  base type to test and the guard to check the predicate in. Refinement checks at
  the real narrowing sites (typed `let`, parameter, return) are unchanged.

- **Fixed: class field names were global variables.** Declaring any class made
  every one of its field names — private ones included — a readable *and
  assignable* global initialized to nil:

  ```nex
  class Account
    feature balance: Integer
    create make(v: Integer) do balance := v end
  end
  print(balance)          -- typechecked; printed nil
  ```

  The first pass (`collect-class-info`) binds field names as variables so a
  constant's initializer can name a sibling constant (`B = A + 1`); it bound them
  into the caller's env, which at top level is the program's global scope. That
  is a void-safety hole in the place the language makes its strongest promise,
  and it quietly absorbed typos: any misspelling colliding with a field name
  anywhere in the program became nil instead of a compile error. The scope is now
  local to the pass and seeded with inherited *constants* only. Field access
  inside a class is unaffected — `check-class` binds fields properly, honouring
  visibility and generic substitution.

  Two things had come to lean on the leak, both now fixed at the root: lowering
  had no `:old` case and inferred `old balance` from an env with no class
  context, and `constant-nex-type` inferred a constant's initializer in the
  reader's scope rather than the declaring class's (so `print(Base.B)` with
  `B = A + 5` resolved `A` only via the leak).

- **Breaking: in a `match` field pattern, `:` means a type and `as` renames.**
  A field pattern's colon used to do three unrelated jobs — pin a field to a
  literal (`Move(dx: 0)`), narrow it to a type (`Ok(inner: Some(value))`), and,
  with a bare identifier, *rename* it (`Shipped(tracking: t)`). The rename reads
  exactly like the type annotation `x: T` is everywhere else in Nex while
  meaning the opposite, and it collided with the type form: dropping the parens
  from a working nested pattern silently flipped "test the type" into "rename to
  a local". A builtin type name in that position was not even spellable —
  `String` is a keyword token, not an identifier, so `when Err(s: String)` was a
  *syntax* error.

  Now the name left of the colon is always a field, `:` means only "this field
  has this type", and renaming moves to `as`, which already means "bind under
  this name" at clause level:

  ```nex
  when Shipped(tracking as t)   then track(t)         -- was: tracking: t
  when Box(content: Circle)     then use(content)     -- narrows and binds
  when Box(content: String)     then say(content)     -- builtins now spellable
  when Ok(inner: Some[Integer](value as x)) then use(x)
  ```

  A bare `field: Type` narrows the field and binds it under its own name; with
  sub-patterns you reach the value through them, so the field itself is not
  bound. Like a guard, a type pattern is a test and does not count toward
  exhaustiveness. To ignore a field, simply do not name it.

  **Literal field patterns are removed.** `Move(dx: 0)` was sugar for
  `Move(dx) if dx == 0`. It gave `:` a second meaning, and — alone among the ways
  of naming a field — it did not *bind* the field it named, so
  `when Ok(value: 10) then print(value)` printed nil. Write the guard:

  ```nex
  when Move(dx, dy) if dx = 0 and dy = 0 then stay()
  ```

  **Migration.** Every old spelling is rejected rather than reinterpreted, and
  each error names its replacement: `` `t` is not a type. To bind the field to a
  local named `t`, write `tracking as t` ``; for `field: _`, omit the field; for
  `field: <literal>`, the guard form.

- **New: operator aliases** — a class feature can bind itself to an arithmetic
  operator with an `alias` clause (`minus(other: Money): Money alias "-"`). The
  operator becomes exactly sugar for the call, so the feature's `require` and
  `ensure` clauses hold at the operator too: `a - b` checks `same_currency` just
  as `a.minus(b)` does. Aliases are inherited, so an operator declared on a
  deferred parent dispatches to a descendant's override.

  The mechanism is deliberately narrow. Only `+ - * / % ^` may be aliased — no
  new symbols can be invented — and only arithmetic: ordering already dispatches
  through `Comparable`'s `compare` and `=` through `equals`, so a class earns the
  comparison operators by inheriting `Comparable`, not by aliasing. An alias is
  consulted only after the numeric (and, for `+`, String) paths decline, so it
  can never shadow built-in arithmetic.

  Built-in `Integer`/`Real` arithmetic is unaffected at runtime: for a program
  that declares no alias, the emitted bytecode is byte-for-byte identical to
  before, and lowering costs one set-membership test per binary node.

  `alias` is a soft keyword: it means this only in a routine signature, and
  remains usable as the name of a variable, field, parameter, or routine
  (unlike `union` and `where`, which are soft only as member names). Nothing
  that parsed before this change stops parsing.

  Also fixed: `nex format` now preserves an `alias` clause instead of dropping it.

- **Fixed: constrained generics now compile.** `function f[T -> Bound](…)` could
  call the routines of `Bound` on a `T` only when `Bound` was a builtin such as
  `Comparable`; a user-class bound type-checked and ran on the interpreter but
  failed to compile with "Unsupported target call expression for lowering". The
  receiver is an ordinary Nex object at runtime, so it now lowers to the same
  dynamic dispatch any user-class call uses. Reading a *field* through a bound
  works as well, and a no-arg routine written without parentheses (`x.describe`)
  dispatches as a routine rather than being misread as a field access.

- **Fixed: a subclass constructor could leave an inherited field void.** Void
  safety checked that a constructor initializes the attachable fields a class
  *declares*, but not the ones it inherits: a subclass constructor that never
  reached the parent's left the parent's attachable field nil, in the one place
  the language promises it cannot be. A constructor that does not reach its
  parent's is now rejected, with an error naming the field — the constructor
  looks complete on its own, and what is missing comes from elsewhere in the
  file. Checking direct parents covers a chain, since each link's own check
  already guarantees it reaches the next. A detachable (`?A`) field may be void
  and forces nothing; neither does a builtin-typed field, which has a zero value.
  A subclass that declares no constructor of its own inherits the parent's, which
  already initialize.

- **Fixed: an undefined type name in an annotation was not reported.** A new
  validation pass runs once every class, alias, and import is known but before
  body checking, so an undefined type is named directly instead of spraying
  unrelated errors from the code that uses it. Error collection is bounded. A
  bare undefined *parent class* is left to the dedicated inheritance check, which
  gives a clearer message.

- **Fixed: a non-generic class inheriting an instantiated generic was not
  assignable to the parent type** — `class IntBox inherit Box[Integer]` did not
  satisfy a `Box[Integer]` parameter. The compiled backend now handles inherited
  generics directly as well, so these programs no longer fall back to the
  interpreter.

- **Fixed: `old` now compares structurally.** An `ensure` clause comparing `old
  state` to the current one compared by reference, so a mutated object looked
  unchanged.

- **Fixed: a user feature may be named with a `__` prefix.** The synthetic
  invariant method was emitted as `__invariant`, which a user feature of that
  name collided with. It is now `$invariant`; `$` is forbidden in identifiers by
  the grammar, so the synthetic name cannot collide with anything spellable.

- **Fixed: type-checker and intern ordering bugs**, including intern handling in
  the REPL. Invariants now compile to bytecode rather than round-tripping through
  the interpreter, and validation is gated on a class actually declaring one.
  Compiled output no longer embeds unreachable class definitions.

## 0.2.0 - 2026-07-11

- **New: `union` declarations** — a concise syntax for sum types. `union Name`
  followed by a list of named variants (`Placed(id: String, total: Real)`, or a
  bare name for a payload-free variant) declares a closed family of data
  variants. It desugars to the existing `sealed deferred class` parent plus one
  inheriting class per variant with an auto-generated `make` constructor, so
  construction, generics, `match`, and exhaustiveness checking are unchanged. A
  `union` declares data only; a variant needing methods, invariants, or a
  constructor contract stays in the explicit sealed-class form. `union` is a
  soft keyword (it remains usable as a member name such as `Set.union`).
- **New: refinement types** — `declare type Quantity = Integer where n: n > 0`
  narrows a base type by a predicate. A refinement is not a class: it is erased
  to the base representation (a `Quantity` *is* an `Integer`, usable in any
  arithmetic), and the predicate is checked only where a base value is narrowed
  in — a typed `let`, a parameter, a return, or a `convert`. Widening is free,
  operations on refinements yield the base type, and the checks are elided under
  `skip-contracts` like every other contract. `where` is a soft keyword.
- **New: richer pattern matching** — a `match` clause can now destructure a
  variant's fields by name (`when Placed(id, total)`), rename a field
  (`when Shipped(tracking: t)`), ignore one (`_`), require a literal field
  value, match nested patterns, and carry an `if` guard evaluated after the
  structural match. Guarded, literal, and nested clauses do not count toward
  exhaustiveness, so a variant covered only by such a clause still needs an
  unguarded clause, a wildcard, or `else`. Destructuring is pure walker sugar;
  guards, literals, and nesting run on the JVM and interpreter backends.
- **New: standard `Result` and `Option`** — `intern data/Result` and
  `intern data/Option` ship `Result[T, E]` (`Ok` / `Err`, with independent
  value and error types so errors thread up without rewrapping) and `Option[T]`
  (`Some` / `None`). Query and unwrap are methods (`is_ok`/`is_err`/`unwrap_or`,
  `is_some`/`is_none`/`get_or`); the transforming combinators are free functions
  (`result_map`/`result_and_then`/`result_map_err`,
  `option_map`/`option_and_then`/`option_filter`). Three enabling changes made
  this possible: `intern` now exports a library's free functions (not only its
  classes) to the typechecker and compiled backend; `match` dispatches on a
  generic sealed class's base name at runtime; and an exhaustive `match` with no
  `else` now satisfies definite assignment (a combinator whose whole body is
  such a match no longer needs a dummy default).
- Fixed a compiled-backend lowering failure ("Unable to infer expression type
  during lowering") on a nested `match` whose inner subject is a method call on
  a value of a generic type parameter (e.g. `ok.value.resolve(…)`); the program
  type-checked but could not be lowered, though it ran under `--interpret`.
- Fixed a `StackOverflowError` in the interpreter (`nex.types.builtins/nex-object?`)
  triggered by the same nested-match-over-a-recursive-method construct.
- **Breaking:** the **JavaScript backend has been removed**, leaving a single
  JVM implementation. The Nex→JavaScript generator (`nex.generator.javascript`),
  the ClojureScript/Node interpreter runtime (shadow-cljs, `package.json`,
  `nex-wrapper.js`, `bin/nex-node.js`, the platform-diff harness), and the
  `nex compile js` / `./install.sh nodejs` targets are all gone. The interpreter,
  typechecker, lowering, and runtime source moved from `.cljc` to `.clj` and the
  `#?(:cljs …)` reader conditionals were dropped. `nex compile` now accepts only
  the `jvm` target. The `import X from "…"` and `with "javascript"` surface
  syntax still parses but has no backend that consumes it.

- **Breaking:** function and method parameters are now **contravariant** and
  return types **covariant** (previously parameters were covariant). A function
  value or overriding routine may *widen* a parameter and *narrow* a return, but
  not the reverse — making conformance a sound, local check. Override conformance
  is now enforced at the definition site (an override that narrows a parameter or
  returns a non-conforming type is rejected there, naming the routine and
  position), which also closes a case where a non-conforming return override was
  previously accepted. Function-value assignment now enforces the same rule
  (it was previously checked too leniently). Generic signatures are resolved
  through inheritance before the check, so an override of a method inherited from
  e.g. `Container[Integer]` is verified with the type parameter substituted.
  To keep a covariant-style override, retain the wider parameter type and narrow
  inside the body with `convert`/`match`, or use generics. See
  `docs/md/VARIANCE.md`.
- **Breaking:** the `when` expression now requires `then` before the consequent,
  matching the `when ... then` shape used by `match`/`select` clauses.
  Write `when cond then a else b end` instead of `when cond a else b end`.
- **Breaking:** the remainder operator `%` is **truncated** (sign of the
  dividend, like C/Java) on every backend, for Integer and Real alike:
  `-7 % 3` is now `-1` everywhere. Previously the interpreter used floored
  (Python-style) semantics while compiled code truncated, so programs could
  observe different results per backend.
- **Breaking:** `convert` never changes numeric representation: a statically
  numeric-to-numeric conversion (`convert i to r: Real` with `i: Integer`, or
  the reverse) is now a compile-time error. An Integer already widens
  implicitly where a Real is expected, and `Real.round()` yields an Integer.
  At runtime, an `Any`-sourced convert to a different numeric class yields
  `false` on both backends (previously the compiled backend crashed).
- **Breaking:** `nex <file>.nex` runs on the compiled JVM backend **only**.
  A program outside the compiled subset is an error naming the unsupported
  construct; pass `--interpret` to run on the tree-walking interpreter
  explicitly. A runtime failure of the compiled program is reported as the
  program's outcome — the program is no longer silently re-executed under the
  interpreter (side effects now run exactly once).
- **Breaking:** the REPL's `:backend interpreter|compiled|status` commands are
  removed; the compiled backend is the only REPL backend. The debugger
  (`:debug on`, breakpoints, watchpoints) is unaffected.
- **Breaking:** `lib/time` and `lib/io/path` used the undeclared type name
  `Integer64`; those signatures now say `Integer` (which is 64-bit).
- Numeric conformance fixes, identical on both backends per the Definition's
  §B.3: NaN ordering follows IEEE (every `<` `<=` `>` `>=` against NaN is
  false); `MIN_LONG / -1` raises on overflow; integer division by zero reports
  "Division by zero" (compiled code previously leaked the host's "/ by zero");
  `5 == 5.0` is `true` (`==` coincides with `=` on scalars); the interpreter's
  32-bit bitwise operations no longer raise on values that overflow an int
  (`(1).bitwise_left_shift(31)` is `-2147483648` everywhere).
- Fixed `convert` bindings: the bound variable now lives in a reference slot
  (it is detachable), so a failed convert binds `nil` and yields `false`
  instead of crashing (NPE, or a VerifyError when the guarded branch narrowed
  the type).
- Fixed compiled-backend dispatch bugs: methods inherited from a generic
  parent no longer fail with `ClassNotFoundException` for the type parameter;
  calls on ordinary Nex values inside a `with "java"` block dispatch normally
  instead of being routed to host reflection; a method call on a nil receiver
  reports "Used a value that is void (nil)" instead of a raw JVM message.
- Closed the remaining compiled-subset gaps, so the whole standard library and
  every bundled example compile: named constructors on imported Java classes,
  `create Map` / `create Set`, the full builtin free-function return-type
  table (datetime/regex/path/file/json/http), paren-less builtin-method
  chains (`x.to_string`), and a compiler crash on `examples/apl.nex`.
- Internal: the builtin runtime — the per-type method table, free-function
  builtins, tasks/channels, heaps/atomics, Java interop — moved out of the
  interpreter into the engine-neutral `nex.types.builtins` and
  `nex.types.concurrency` namespaces (engine specifics injected via
  `set-engine-hooks!`). `nex.lower` no longer depends on `nex.interpreter`.
  The backend-alignment plan and remaining work are tracked in
  `docs/md/BACKEND_ALIGNMENT.md`.

## 0.1.1-beta - 2026-03-23

- Made the JVM-compiled backend the default REPL backend.
- Kept automatic interpreter fallback for unsupported inputs.
- Kept `:backend interpreter` as the explicit escape hatch.
- Added `.nex -> .class` and standalone shaded JAR compilation via `compile jvm`.
- Completed broad JVM compiler coverage across:
  - classes, inheritance, `super-calls`, generics, `convert`
  - contracts and exceptions
  - closures and higher-order functions
  - concurrency, channels, tasks, `select`
  - `import`, `intern`, and `with "java"`
- Added compiled REPL soak and parity coverage for long progressive sessions.
- Added interpreter and compiled validation for tutorial and book examples.
- Added micro and soak performance gates for the compiled REPL.
- Added a JVM bytecode translation reference to the design book.
