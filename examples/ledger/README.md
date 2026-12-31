# A ledger: prove the core, test the rest

A small REST service that moves money between accounts, for a fee, and keeps
them in SQLite. The few rules that must not be wrong are in a file of their
own, where `nex verify` proves them. The rest is ordinary code, with
ordinary tests.

| File | What it does | How it is checked |
|---|---|---|
| `ledger_core.nex` | the fee, and the balances after a transfer | proved, for every input |
| `ledger.nex` | puts the core and the database together, and refuses what a customer gets wrong | contracts as it runs, `checks.nex` |
| `ledger_store.nex` | the tables, through Java's JDBC | `checks.nex` |
| `ledger_api.nex` | JSON over HTTP | `checks.nex` |
| `server.nex` | the program | |

## Proving the core

This needs only Nex and Z3 (`nex install z3`):

```text
nex verify --strict ledger_core.nex
nex weak ledger_core.nex
```

The first proves that a transfer loses no cent and makes none, that nobody is
overdrawn or over the limit, which is the invariant of `Balances`, and that
the fee is the rate, rounded up to a cent, and never more than the amount. The second looks for contracts that say too little, and
finds none.

## Running it

It needs the SQLite driver, which is not part of Nex:

```text
curl -o sqlite-jdbc.jar https://repo1.maven.org/maven2/org/xerial/sqlite-jdbc/3.55.0.0/sqlite-jdbc-3.55.0.0.jar
nex checks.nex --classpath sqlite-jdbc.jar
nex server.nex --classpath sqlite-jdbc.jar
```

Its SHA-256 is `e3c658125a6faf6399baa84bb4418c739f4eab8266be9648c0c1a0df97ec2c0f`.
Then, in another terminal:

```text
$ curl localhost:8080/accounts -d '{"name": "ann", "balance": 10000}'
{"name":"ann","balance":10000}
$ curl localhost:8080/accounts -d '{"name": "bob", "balance": 0}'
{"name":"bob","balance":0}
$ curl localhost:8080/transfers -d '{"from": "ann", "to": "bob", "amount": 2501}'
{"amount":2501,"fee":13,"balance":7486}
$ curl localhost:8080/transfers -d '{"from": "ann", "to": "bob", "amount": 7487}'
{"error":"ann cannot pay 7487 and a fee of 38"}
$ curl localhost:8080/accounts/ann/transfers
{"name":"ann","transfers":[{"from":"ann","to":"bob","amount":2501,"fee":13}]}
```

There is no login, so it is not for real money.

## What the proof does not say

The proof is about `settle`: given these three balances, the new ones are
right. It leaves these to the code around it:

- **That the balances are still true when the new ones are saved.** Two
  transfers at once could both read the old ones. `ledger.nex` reads and
  writes inside one database transaction, and `checks.nex` makes 400
  transfers from 8 customers at once and counts the cents.
- **That the balances are of different accounts.** From ann to ann, saving
  the payer's new balance and then the receiver's would make money.
  `ledger.nex` refuses it.
- **That the balances it is given are in range.** They come from the
  database, about which nothing is proved. The `require` of `Balances.make`
  is checked as the program runs, so a balance that is not in range stops the
  transfer before any money moves.
- **That the SQL is right.** That is tested.
