# Built-in Functions

A program may not define a free function with the same name as a built-in; the
type checker rejects it. Built-ins prefixed `__` are internal helpers for the
standard library classes and are not part of the public API.

## `print`

```nex
print(...args)
```

Writes all arguments to interpreter output as a space-separated line. Returns `nil`.

## `println`

```nex
println(...args)
```

Same output behavior as `print` in the current interpreter. Returns `nil`.

## `type_of`

```nex
type_of(value): String
```

Returns the runtime type name.

## `type_is`

```nex
type_is(type_name: String, value): Boolean
```

Checks runtime type compatibility (including `Any` as the universal root type,
built-in inheritance relationships like scalar types implementing
`Comparable`, and cursor types matching `Cursor`).

## `sleep`

```nex
sleep(ms: Integer)
```

Blocks the current task for approximately `ms` milliseconds. Returns `nil`.

`ms` must be a non-negative integer.

## `exit`

```nex
exit(status: Integer)
```

Terminates the process immediately with the given exit status, equivalent to
Java's `System.exit(status)`. Does not return.

## `random_real`

```nex
random_real(): Real
```

Returns a pseudorandom real value in `[0.0, 1.0)`.

## `hint_spin`

```nex
hint_spin()
```

Advisory only. Tells the runtime that the current thread is in a spin-wait loop.
Returns `nil`.

Rules:

- does not block
- does not change program-visible state
- may map to a platform primitive or a no-op
- safe to call repeatedly inside retry loops

## `http_get`

```nex
http_get(url: String): Http_Response
http_get(url: String, timeout_ms: Integer): Http_Response
```

Performs an HTTP GET request and returns an `Http_Response` object.

Rules:

- `url` must be a string
- `timeout_ms`, when provided, must be a non-negative integer
- network failures are raised as runtime errors

This primitive is intended to support `lib/net/http_client.nex`. A program
that calls it gets `Http_Response` from that library automatically, as if it
had written `intern net/Http_Client`.

## `json_parse`

```nex
json_parse(text: String): Any
```

Parses JSON text into Nex values.

Returned value mapping:

- object -> `Map[String, Any]`
- array -> `Array[Any]`
- integer -> `Integer`
- decimal/exponent -> `Real`
- `null` -> `nil`

An object's keys keep the order they were written in. An object with the
same key twice is an error that names where it is:
`Json: points[2] has key "x" twice`.

This primitive is intended to support `lib/data/json.nex`.

## `json_parse_lenient`

```nex
json_parse_lenient(text: String): Any
```

Like `json_parse`, but an object may have the same key twice: the last value
is kept, at the place of the first.

This primitive is intended to support `lib/data/json.nex`.

## `json_stringify`

```nex
json_stringify(value: Any): String
```

Serializes Nex `Map`, `Array`, scalar values, and `nil` into JSON text. A
`Map`'s keys are written in the map's own order.

This primitive is intended to support `lib/data/json.nex`.

## `http_server_create`

```nex
http_server_create(port: Integer)
```

Creates an opaque HTTP server handle used by `lib/net/http_server.nex`. A
program that calls this or any other `http_server_*` builtin gets
`Http_Request` and `Http_Server_Response` from that library automatically,
as if it had written `intern net/Http_Server`.

## `http_server_get`

```nex
http_server_get(handle, path: String, handler: Function(req: Http_Request): Http_Server_Response)
```

Registers a GET route on an opaque server handle.

## `http_server_post`

```nex
http_server_post(handle, path: String, handler: Function(req: Http_Request): Http_Server_Response)
```

Registers a POST route on an opaque server handle.

## `http_server_put`

```nex
http_server_put(handle, path: String, handler: Function(req: Http_Request): Http_Server_Response)
```

Registers a PUT route on an opaque server handle.

## `http_server_delete`

```nex
http_server_delete(handle, path: String, handler: Function(req: Http_Request): Http_Server_Response)
```

Registers a DELETE route on an opaque server handle.

## `http_server_start`

```nex
http_server_start(handle): Integer
```

Starts an opaque server handle and returns the bound port.

## `http_server_stop`

```nex
http_server_stop(handle)
```

Stops an opaque server handle.

## `http_server_is_running`

```nex
http_server_is_running(handle): Boolean
```

Reports whether an opaque server handle is currently listening.

## `http_post`

```nex
http_post(url: String, body_text: String): Http_Response
http_post(url: String, body_text: String, timeout_ms: Integer): Http_Response
```

Performs an HTTP POST request with a text body and returns an `Http_Response` object.

Rules:

- `url` must be a string
- `body_text` must be a string
- `timeout_ms`, when provided, must be a non-negative integer
- network failures are raised as runtime errors

This primitive is intended to support `lib/net/http_client.nex`. A program
that calls it gets `Http_Response` from that library automatically, as if it
had written `intern net/Http_Client`.


## `http_request`

```nex
http_request(method, url, body_text: String, headers: Map[String, String]): Http_Response
http_request(method, url, body_text: String, headers: Map[String, String], timeout_ms: Integer): Http_Response
```

Performs an HTTP request with any method (`"GET"`, `"POST"`, `"PUT"`,
`"DELETE"`, ...), a text body and request headers, and returns an
`Http_Response` object. An empty `body_text` sends an empty body.

Rules:

- `method`, `url` and `body_text` must be strings
- `headers` must be a `Map[String, String]`; each entry is sent as one header
- `timeout_ms`, when provided, must be a non-negative integer
- network failures are raised as runtime errors

Like `http_post`, it supports `lib/net/http_client.nex` (`Http_Client.request`),
and a program that calls it gets `Http_Response` automatically.
## `await_any`

```nex
await_any(tasks: Array[Task[T]]): T
```

Waits for the first task in `tasks` to complete and returns its result.

Rules:

- `tasks` must be an array of tasks
- an empty array is an error
- if the first completed task failed, the failure is re-raised

## `await_all`

```nex
await_all(tasks: Array[Task[T]]): Array[T]
```

Waits for all tasks in `tasks` and returns an array of results in input order.

Rules:

- `tasks` must be an array of tasks
- if a task fails, the failure is re-raised when collecting results

## Examples

```nex
print("hello", 42, true)
println("done")

let x := 12
print(type_of(x))                 -- "Integer"
print(type_is("Comparable", x))   -- true
print(type_is("String", x))       -- false

let response: Http_Response := http_get("https://example.com")
print(response.status())

let fast: Task[Integer] := spawn do
  result := 2
end

let slow: Task[Integer] := spawn do
  sleep(10)
  result := 1
end

print(await_any([slow, fast]))    -- 2
print(await_all([slow, fast]))    -- [1, 2]
```
