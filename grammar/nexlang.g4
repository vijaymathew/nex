grammar nexlang;

/*
 * =========================
 *        PARSER RULES
 * =========================
 */

program
    : (importStmt | internStmt | classDecl | unionDecl | extendDecl | lemmaDecl | declareTypeDecl | declareFunctionDecl | statement)* EOF
    ;

importStmt
    : IMPORT IDENTIFIER ('.' IDENTIFIER)* (FROM STRING)?
    ;

internStmt
    : INTERN IDENTIFIER ('/' IDENTIFIER)* (AS IDENTIFIER)?
    ;

classDecl
    : SEALED? DEFERRED? CLASS IDENTIFIER genericParams?
      noteClause?
      inheritClause?
      classBody
      invariantClause?
      END
    ;

// Concise sum-type declaration. Desugars in the walker to a
// `sealed deferred class` parent plus one `class ... inherit Parent`
// per variant (see src/nex/walker.clj :unionDecl). Payloads become
// feature fields plus an auto-generated `make` constructor.
//
// The optional leading `enum` keyword — allowed only when every variant is
// payload-free — enriches the enumeration with interned members, declaration-
// order Comparable, and a `values` array (see enum-parent-class in the walker).
unionDecl
    : ENUM? UNION IDENTIFIER genericParams?
      noteClause?
      unionVariant+
      END
    ;

unionVariant
    : IDENTIFIER ('(' paramList? ')')?
    ;

// Adds features to an existing class from outside its declaration
// (docs/proposals/open-features.md): `extend Shape feature ... end`. The
// walker merges the sections into the target class (see nex.extend).
//
// `extend` is a SOFT keyword, matched the same way as `alias` and `where`: a
// plain IDENTIFIER whose spelling the walker checks, so `extend` stays usable
// as an ordinary name. No statement can be followed by `feature`, so an
// identifier, a type name and then `feature` can only begin this rule.
extendDecl
    : IDENTIFIER extendTarget genericParams?
      noteClause?
      featureSection+
      END
    ;

extendTarget
    : qualifiedName
    | INTEGER_TYPE
    | REAL_TYPE
    | CHAR_TYPE
    | BOOLEAN_TYPE
    | STRING_TYPE
    ;

// A lemma states a fact and proves it, for `nex verify`
// (docs/proposals/static-contracts.md, Lemmas): `lemma sum_formula(n:
// Integer) require ... variant ... do ... ensure ... end`. It has no result,
// and a run never runs it: a call of one evaluates its arguments and
// nothing else.
//
// `lemma` is a SOFT keyword, as `extend` is: a plain IDENTIFIER whose
// spelling the walker checks. No statement begins with an identifier, a
// second identifier and `(`, so this can only begin this rule.
lemmaDecl
    : IDENTIFIER IDENTIFIER '(' paramList? ')' noteClause? requireClause? variantClause? DO block ensureClause? END
    ;

// Reached through `statement`, so that it may be written inside a block too.
// At the top level it declares a free function; inside a block it is a local
// closure, bound exactly as `let f := fn (...) ... end` binds `f` (see
// `handle-program` and `handle-local-function-decl` in walker.clj).
functionDecl
    : FUNCTION IDENTIFIER genericParams? '(' paramList? ')' (':' type)? noteClause? requireClause? variantClause? DO block ensureClause? rescueClause? END
    ;

declareFunctionDecl
    : DECLARE FUNCTION IDENTIFIER genericParams? '(' paramList? ')' (':' type)? noteClause?
    ;

// `declare type X = Base` is a structural alias. With an optional `where`
// predicate it becomes a refinement type: Base narrowed by a boolean predicate,
// checked at narrowing boundaries (see the refinement pass in walker.clj). An
// optional `genericParams` (`declare type Pair[T] = Function(T, T): T`) makes
// it a generic alias: `Base` may mention those names freely, and a use site
// substitutes them via `genericArgs` the same way a class does
// (`Pair[Integer]`) -- see expand-type-aliases in typechecker.clj.
declareTypeDecl
    : DECLARE TYPE_KW IDENTIFIER genericParams? EQUAL type whereClause?
    ;

// `where` is a SOFT keyword, matched the same way as `alias` (see aliasClause
// below): a plain IDENTIFIER, with the spelling checked by the walker. That
// keeps `where` usable as an ordinary name — a variable, field, parameter, or
// routine — which a reserved word would forbid.
whereClause
    : IDENTIFIER IDENTIFIER ':' expression
    ;

genericParams
    : '[' genericParam (',' genericParam)* ']'
    ;

genericParam
    : QMARK? IDENTIFIER (ARROW IDENTIFIER)?
    ;

classBody
    : (featureSection | constructorSection)*
    ;

inheritClause
    : INHERIT inheritEntry (',' inheritEntry)*
    ;

inheritEntry
    : typeName typeArgs?
    ;

typeName
    : qualifiedName
    | FUNCTION_TYPE
    ;

featureSection
    : visibilityModifier? FEATURE featureMember+
    ;

visibilityModifier
    : PRIVATE
    ;

constructorSection
    : CREATE constructorDecl+
    ;

featureMember
    : fieldDecl
    | methodDecl
    ;

fieldDecl
    : ONCE? IDENTIFIER ':' type (EQUAL expression)? noteClause?
    | IDENTIFIER EQUAL expression noteClause?
    ;

constructorDecl
    : IDENTIFIER ('(' paramList? ')')? requireClause? variantClause? DO block ensureClause? rescueClause? END
    ;

// A deferred routine may state the contract every implementation inherits:
// `require` before `deferred`, `ensure` after it. An `ensure` needs a closing
// `end`, since otherwise a following `name: Type` field would read as one more
// labelled postcondition; `deferred` already ends a `require`.
//
// A routine with no parameters may leave out the parentheses, as with a body
// (`area: Real deferred`). Without them the `deferred` is required: `area: Real`
// on its own is a field.
//
methodDecl
    : IDENTIFIER ('(' paramList? ')')? (':' type)? aliasClause? noteClause? requireClause? variantClause? DO block ensureClause? rescueClause? END
    | IDENTIFIER '(' paramList? ')' (':' type)? aliasClause? noteClause? (requireClause? DEFERRED (ensureClause END)?)?
    | IDENTIFIER (':' type)? aliasClause? noteClause? requireClause? DEFERRED (ensureClause END)?
    ;

// Binds an operator symbol to this feature, e.g. `alias "-"`. The operator is
// then sugar for the call, contracts and all. Only the fixed operator set may be
// aliased; no new symbols can be invented.
//
// `alias` is a SOFT keyword: it is matched here as a plain IDENTIFIER (nothing
// else may appear at this position, so there is no ambiguity) and the walker
// checks the spelling. That keeps `alias` usable as an ordinary name — a
// variable, field, parameter, or routine — which a reserved word would forbid.
aliasClause
    : IDENTIFIER STRING
    ;

paramList
    : param (',' param)*
    ;

param
    : IDENTIFIER (',' IDENTIFIER)* (':' type)?
    ;

type
    : QMARK type
    | INTEGER_TYPE
    | REAL_TYPE
    | CHAR_TYPE
    | BOOLEAN_TYPE
    | STRING_TYPE
    | functionType
    | qualifiedName typeArgs?
    ;

// A class name, optionally qualified by the module path it was `intern`ed
// under (docs/proposals/namespaces.md) — `finance/Account`, matching the
// exact `intern finance/Account` spelling that brought it into scope. `/` is
// reused rather than `.` because `.` is already `createExpression`'s factory-
// call suffix (`create Account.make(...)`); `/` only ever appears here and in
// `internStmt`, never inside `expression` (where it means division), so there
// is no shared parse point for the two meanings to collide.
qualifiedName
    : IDENTIFIER ('/' IDENTIFIER)*
    ;

functionType
    : FUNCTION_TYPE ('(' functionTypeParams? ')' (':' type)?)?
    ;

functionTypeParams
    : functionTypeParam (',' functionTypeParam)*
    ;

functionTypeParam
    : IDENTIFIER ':' type
    | type
    ;

typeArgs
    : '[' type (',' type)* ']'
    ;

requireClause
    : REQUIRE assertion+
    ;

ensureClause
    : ENSURE assertion+
    ;

rescueClause
    : RESCUE block
    ;

assertion
    : IDENTIFIER ':' expression
    ;

invariantClause
    : INVARIANT assertion+
    ;

noteClause
    : NOTE STRING
    ;

/*
 * =========================
 *         STATEMENTS
 * =========================
 */

block
    : statement*
    ;

statement
    : assignment
    | localVarDecl
    | functionDecl
    | scopedBlock
    | ifStatement
    | loopStatement
    | repeatStatement
    | acrossStatement
    | withStatement
    | raiseStatement
    | retryStatement
    | assertStatement
    | caseStatement
    | matchStatement
    | selectStatement
    | expression
    ;

caseStatement
    : CASE expression OF caseClause+ (ELSE statement)? END
    ;

caseClause
    : literal (',' literal)* THEN statement
    ;

matchStatement
    : MATCH expression OF matchClause+ (ELSE block)? END
    ;

// A match clause may destructure the matched variant's payload fields by name
// (`Placed(id, total)`), bind the whole value (`as v`), both, or neither
// (`Draft`). `_` is a catch-all. Destructuring/wildcard desugar in the walker
// to the plain type-dispatch form, so the backends are unchanged.
//
// No leading keyword, unlike `caseClause` below (which has none either) and
// `selectClause` (which needs `WHEN` since its header is a full `expression`,
// indistinguishable from a plain statement). Here the header is a `typeName`
// and the body is a single `statement` rather than an open `block`: a clause
// is exactly one production wide, so the parser never needs a keyword to see
// where it ends and the next one begins — the same reason `caseClause` needs
// none. A multi-statement arm is written with `do ... end`.
matchClause
    : typeName typeArgs? ('(' fieldPattern (',' fieldPattern)* ')')? (AS IDENTIFIER)? (IF expression)? THEN statement
    ;

// The identifier *before* the colon always names a field of the variant; `:`
// means "this field has this type", and `as` renames the field's binding.
//
// `IDENTIFIER ':' literal` is kept only to diagnose it: literal field patterns
// were removed in favour of the guard they desugared to, and the walker rejects
// this alternative with the guard spelling. Deleting it here instead would make
// `Move(dx: 0)` an opaque "no viable alternative" parse error.
fieldPattern
    : IDENTIFIER ':' literal          // removed — rejected in the walker
    | IDENTIFIER ':' patternType ('(' (fieldPattern (',' fieldPattern)*)? ')')?   // field must be a patternType, optionally matching its payload
    | IDENTIFIER AS IDENTIFIER        // bind field to a differently-named local
    | IDENTIFIER                      // bind field to a local of the same name
    ;

// The types nameable in a pattern: a runtime type test, so no `?T` (a test for
// "possibly nil" is not one) and no structural function type.
patternType
    : INTEGER_TYPE
    | REAL_TYPE
    | CHAR_TYPE
    | BOOLEAN_TYPE
    | STRING_TYPE
    | typeName typeArgs?
    ;

selectStatement
    : SELECT selectClause+ timeoutClause? (ELSE block)? END
    ;

selectClause
    : WHEN expression (AS IDENTIFIER)? THEN block
    ;

timeoutClause
    : TIMEOUT expression THEN block
    ;

scopedBlock
    : DO block rescueClause? END
    ;

ifStatement
    : IF expression THEN block (ELSEIF expression THEN block)* (ELSE block)? END
    ;

loopStatement
    : FROM block invariantClause? variantClause? UNTIL expression DO block rescueClause? END
    ;

// An invariant is checked as in a `from` loop: before each pass, and after
// the body. In an `across` it cannot name the element: that is bound in the
// body.
repeatStatement
    : REPEAT expression invariantClause? DO block rescueClause? END
    ;

acrossStatement
    : ACROSS acrossSource AS IDENTIFIER afterClause? invariantClause? DO block rescueClause? END
    ;

// What an `across` goes through: a collection, a cursor, or `lo |..| hi`,
// the integers from lo to hi. An interval can be written only here: it is
// not a value of its own.
acrossSource
    : expression (INTERVAL expression)?
    ;

// `across xs as x after seen` names the elements the loop has finished with,
// for its invariant. `after` is a SOFT keyword, matched the same way as
// `alias` (see aliasClause): a plain IDENTIFIER whose spelling the walker
// checks, so that `after` stays usable as an ordinary name.
afterClause
    : IDENTIFIER IDENTIFIER
    ;

withStatement
    : WITH STRING DO block END
    ;

raiseStatement
    : RAISE expression
    ;

retryStatement
    : RETRY
    ;

// A mid-body assertion. `require` / `ensure` state what holds at a routine's
// boundaries and `invariant` what holds around a loop; `assert` states what
// holds at one point inside a body, which no other clause can express.
//
// The labelled form reuses the same `assertion` rule as those clauses, so a
// failure reports a name:  assert non_empty: items.length > 0
// The bare form takes a plain expression and reports the line instead:
//                          assert i < n
// Both lower to the same contract-violation check the other clauses emit.
// `assertion+` is tried first: only a labelled assertion can have an
// IDENTIFIER followed by ':', so the two forms never collide.
assertStatement
    : ASSERT (assertion+ | expression)
    ;

spawnExpression
    : SPAWN DO block rescueClause? END
    ;

// A loop's variant, and a recursive routine's, after its `require`: an
// Integer that each pass, or each call in a cycle of routines calling one
// another, must make smaller, and never below 0
// (docs/proposals/static-contracts.md, Termination).
variantClause
    : VARIANT expression
    ;

assignment
    : IDENTIFIER ASSIGN expression
    | primary '.' (IDENTIFIER | UNION) ASSIGN expression
    ;

// `let ghost x := e` declares a ghost variable, which only proofs see
// (docs/proposals/static-contracts.md, Ghost code). `ghost` is a SOFT
// keyword, checked by the walker: it is the first of two names after `let`,
// so `let ghost := 3` still declares a variable named ghost.
localVarDecl
    : LET IDENTIFIER? IDENTIFIER (':' type)? ASSIGN expression
    ;

// Calls in statement position are NOT matched here. They reach the walker
// through `expression`, which restores their statement shapes (see
// `statement-position-node` in walker.clj).
//
// The reason is that any call alternative of `statement` can match a proper
// prefix of the statement and leave the rest to parse as a second statement.
// A bare-identifier alternative matched `a` in `a - 100` and left `- 100` as a
// unary-minus statement (only `-` among the binary operators has a prefix form,
// so only it split), and was removed first. `primary callChain` had the same
// defect through the optional argument list of `memberAccess`: in
// `a.get(1) = 100` the parser saw that consuming `(1)` strands `= 100`, which
// can begin no statement, so it matched `a.get` as a parameterless call and
// left the statement `(1) = 100` — reporting a bogus "undefined field get".
// Routing the whole statement through `expression` removes the escape hatch
// that made the short match viable.
//
// These two rules are consequently unreferenced. They are kept because the
// walker's handlers for them still build the call chain used elsewhere.
methodCall
    : primary callChain
    ;

callChain
    : (memberAccess | callSuffix) postfixPart*
    ;

argumentList
    : expression (',' expression)*
    ;

/*
 * =========================
 *        EXPRESSIONS
 * =========================
 */

expression
    : implication
    ;

// `implies` binds loosest of all and groups to the right:
// `a and b implies c or d` is `(a and b) implies (c or d)`, and
// `a implies b implies c` is `a implies (b implies c)`.
implication
    : logicalOr (IMPLIES implication)?
    ;

logicalOr
    : logicalAnd (OR logicalAnd)*
    ;

logicalAnd
    : equality (AND equality)*
    ;

equality
    : comparison ((IDENTEQUAL | IDENTITYNOTEQUAL | EQUAL | NOTEQUAL) comparison)*
    ;

comparison
    : addition ((LT | LTE | GT | GTE) addition)*
    ;

addition
    : multiplication ((PLUS | MINUS) multiplication)*
    ;

multiplication
    : unary ((STAR | DIV | MOD | POW) unary)*
    ;

unary
    : MINUS unary               # unaryMinus
    | NOT unary                 # unaryNot
    | QMARK postfix AS IDENTIFIER # attachedTest
    | postfix                   # postfixExpr
    ;

postfix
    : primary postfixPart*
    ;

// `genericArgs` here lets a generic free function be pinned to a concrete
// instantiation explicitly, either as a bare reference (`linear_search[Integer]`,
// no call following) or immediately before a call (`linear_search[Integer](2, xs)`).
// Reuses the same `genericArgs` rule `createExpression` already uses. No
// ambiguity with `arrayLiteral`: `[` only starts a fresh `arrayLiteral` as its
// own `primary`, never as a *continuation* of a preceding primary the way a
// `postfixPart` is -- that position accepted no `[` at all before this.
postfixPart
    : memberAccess
    | callSuffix
    | genericArgs
    ;

// `union` is a soft keyword, reserved only in its declaration position
// (unionDecl). It stays usable as a member name — notably Set's `union`
// method (`s.union(...)`) — but, unlike `where` (see whereClause above),
// there is no way for nex source to *declare* a member called `union`:
// fieldDecl/methodDecl/constructorDecl only accept IDENTIFIER, so this
// alternative exists solely to keep reading/calling built-in `union`
// members legal.
memberAccess
    : QMARK? '.' (IDENTIFIER | UNION) ('(' argumentList? ')')?
    ;

callSuffix
    : '(' argumentList? ')'
    ;

primary
    : literal
    | spawnExpression
    | createExpression
    | convertExpression
    | anonymousFunction
    | whenExpression
    | acrossExpression
    | oldExpression
    | THIS
    | SUPER
    | builtinTypeConstant
    | IDENTIFIER
    | '(' expression ')'
    ;

// A constant of a built-in type, `Real.PI`, `Integer.MAX`. `Real` and
// `Integer` are keywords, not IDENTIFIERs, so they need their own rule; the
// walker folds it to a literal. The other numeric types (`Byte.MAX`,
// `Integer32.MIN`, ...) are IDENTIFIERs, so theirs parse as a member access,
// which the walker folds the same way.
builtinTypeConstant
    : (REAL_TYPE | INTEGER_TYPE) '.' IDENTIFIER
    ;

convertExpression
    : CONVERT expression TO IDENTIFIER ':' type
    ;

whenExpression
    : WHEN expression THEN expression ELSE expression END
    ;

// `across xs as x all P end` and `across xs as x some P end`: whether P holds
// for every element, or for some. `all` and `some` are SOFT keywords, like
// `after` (see afterClause): an IDENTIFIER whose spelling the walker checks.
acrossExpression
    : ACROSS acrossSource AS IDENTIFIER IDENTIFIER expression END
    ;

// The second form, `fn (x) => e`, is a function whose result is the
// expression `e`; it extends as far to the right as an expression can.
anonymousFunction
    : FN genericParams? '(' paramList? ')' (':' type)? requireClause? DO block ensureClause? rescueClause? END
    | FN genericParams? '(' paramList? ')' (':' type)? FAT_ARROW expression
    ;

// `old` covers a whole call chain, as in Eiffel: `old box.n` is `old (box.n)`
// and `old twice()` is `old (twice())`. It stops at the first operator, so
// `old count + 1` is `(old count) + 1`.
oldExpression
    : OLD postfix
    ;

// `String` is a keyword token (STRING_TYPE), not an IDENTIFIER, so it is named
// explicitly for the `create String.from_bytes(bytes)` factory.
createExpression
    : CREATE (qualifiedName | STRING_TYPE) genericArgs? ('.' IDENTIFIER ('(' argumentList? ')')?)?
    ;

genericArgs
    : '[' genericArg (',' genericArg)* ']'
    ;

genericArg
    : IDENTIFIER | type
    ;

literal
    : integerLiteral
    | byteLiteral
    | int16Literal
    | int32Literal
    | realLiteral
    | charLiteral
    | booleanLiteral
    | nilLiteral
    | STRING
    | arrayLiteral
    | setLiteral
    | mapLiteral
    ;

/*
 * =========================
 *       LITERALS
 * =========================
 */

integerLiteral
    : INTEGER
    ;

byteLiteral
    : BYTE
    ;

int16Literal
    : INT16
    ;

int32Literal
    : INT32
    ;

realLiteral
    : REAL
    ;

charLiteral
    : CHAR_LITERAL
    ;

booleanLiteral
    : TRUE
    | FALSE
    ;

nilLiteral
    : NIL
    ;

arrayLiteral
    : '[' (expression (',' expression)*)? ']'
    ;

mapLiteral
    : '{' '}'
    | '{' mapEntry (',' mapEntry)* '}'
    ;

mapEntry
    : expression ':' expression
    ;

setLiteral
    : SET_START (expression (',' expression)*)? '}'
    ;

/*
 * =========================
 *         LEXER RULES
 * =========================
 */

CLASS        : 'class';
UNION        : 'union';
ENUM         : 'enum';
SEALED       : 'sealed';
DEFERRED     : 'deferred';
ONCE         : 'once';

MATCH        : 'match';
DECLARE      : 'declare';
FUNCTION     : 'function';
FN           : 'fn';
FEATURE      : 'feature';
PRIVATE      : 'private';
INHERIT      : 'inherit';
AS           : 'as';
DO           : 'do';
END          : 'end';
LET          : 'let';
CREATE       : 'create';
INTERN       : 'intern';
IMPORT       : 'import';
IF           : 'if';
THEN         : 'then';
ELSE         : 'else';
ELSEIF       : 'elseif';
WHEN         : 'when';
FROM         : 'from';
UNTIL        : 'until';
VARIANT      : 'variant';
REQUIRE      : 'require';
ENSURE       : 'ensure';
INVARIANT    : 'invariant';
ASSERT       : 'assert';
OLD          : 'old';
THIS         : 'this';
SUPER        : 'super';
NOTE         : 'note';
WITH         : 'with';
CONVERT      : 'convert';
TO           : 'to';
SPAWN        : 'spawn';
RAISE        : 'raise';
RESCUE       : 'rescue';
RETRY        : 'retry';
REPEAT       : 'repeat';
ACROSS       : 'across';
INTERVAL     : '|..|';
CASE         : 'case';
OF           : 'of';
SELECT       : 'select';
TIMEOUT      : 'timeout';
AND          : 'and';
OR           : 'or';
IMPLIES      : 'implies';
NOT          : 'not';

TYPE_KW        : 'type';
FUNCTION_TYPE  : 'Function';

// Type keywords
INTEGER_TYPE   : 'Integer';
REAL_TYPE      : 'Real';
CHAR_TYPE      : 'Char';
BOOLEAN_TYPE   : 'Boolean';
STRING_TYPE    : 'String';

TRUE         : 'true';
FALSE        : 'false';
NIL          : 'nil';

ASSIGN       : ':=';
ARROW        : '->';
FAT_ARROW    : '=>';

PLUS         : '+';
MINUS        : '-';
STAR         : '*';
DIV          : '/';
POW          : '^';
MOD          : '%';

IDENTEQUAL   : '==';
IDENTITYNOTEQUAL : '!=';
EQUAL        : '=';
NOTEQUAL     : '/=';
QMARK        : '?';
LT           : '<';
LTE          : '<=';
GT           : '>';
GTE          : '>=';

/*
 * -------------------------
 * Numeric Literals
 * -------------------------
 */

/*
 * Real numbers:
 *  - optional integer part
 *  - required dot
 *  - required fractional part
 *  - optional exponent
 *
 * Examples:
 *  3.1415
 *  0.6
 *  .5
 */
REAL
    : DIGITS? '.' DIGITS EXPONENT?
    ;

/*
 * Integer:
 *  Sequence of digits.
 *  Sign handled in parser as unary minus.
 */
INTEGER
    : INTEGER_BODY
    ;

/*
 * Byte: an integer literal with a `u8` suffix, e.g. `12u8`, `0xFFu8`. Its value
 * is range-checked (0..255) by the walker. The suffix is `u8` rather than `b`
 * because `b` is a hex digit (`0x1b`).
 */
BYTE
    : INTEGER_BODY 'u8'
    ;

/*
 * Integer16 / Integer32: an integer literal with an `i16` / `i32` suffix, e.g.
 * `300i16`, `0xFFFFi32`. A negative one is written with a leading `-` (`-5i16`),
 * which the walker folds into the literal. Range-checked by the walker and the
 * typechecker.
 */
INT16
    : INTEGER_BODY 'i16'
    ;

INT32
    : INTEGER_BODY 'i32'
    ;

fragment INTEGER_BODY
    : '0' 'b' BIN_DIGITS
    | '0' 'o' OCT_DIGITS
    | '0' 'x' HEX_DIGITS
    | DIGITS
    ;

fragment DIGITS
    : [0-9] ('_'? [0-9])*
    ;

fragment BIN_DIGITS
    : [0-1] ('_'? [0-1])*
    ;

fragment OCT_DIGITS
    : [0-7] ('_'? [0-7])*
    ;

fragment HEX_DIGITS
    : [0-9a-fA-F] ('_'? [0-9a-fA-F])*
    ;

fragment EXPONENT
    : [eE] [+\-]? DIGITS
    ;

fragment SPECIAL_CHAR_NAME
    : 'nul' | 'space' | 'newline' | 'tab' | 'return'
    ;

/*
 * -------------------------
 * Character Literals
 * -------------------------
 *
 * #A
 * #b
 * #65  (unicode code point)
 */
SET_START
    : '#{'
    ;

CHAR_LITERAL
    : '#' ( ~[0-9 \t\r\n] | SPECIAL_CHAR_NAME | DIGITS )
    ;

/*
 * -------------------------
 * String
 * -------------------------
 */
STRING
    : '"' (~["\\] | '\\' .)* '"'
    | '\'' (~['\\] | '\\' .)* '\''
    ;

/*
 * -------------------------
 * Identifiers
 * -------------------------
 */
IDENTIFIER
    : [a-zA-Z_][a-zA-Z_0-9]*
    ;

/*
 * -------------------------
 * Comments & Whitespace
 * -------------------------
 */
COMMENT
    : '--' ~[\r\n]* -> skip
    ;

WS
    : [ \t\r\n]+ -> skip
    ;
