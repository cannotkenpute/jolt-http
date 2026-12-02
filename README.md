# jolt-http

An explicit HTTP client library for [Jolt](https://github.com/jolt-lang/jolt) —
Clojure compiled to native code on Chez Scheme. It speaks HTTP/1.1 (plain and
HTTPS) directly over Jolt's own `jolt.socket.native` sockets, with TLS against
the system OpenSSL via `jolt.ffi`. **No JVM, no `java.net`, no external HTTP
dependency.**

Jolt already carries two pieces of HTTP machinery, neither of which is a
public, general-purpose client:

- `jolt.mvn-http/fetch` — an internal HTTPS-only, GET-only, body-to-a-file
  utility used by the Maven resolver.
- `ring-chez-adapter` — a Ring HTTP/1.1 **server**.

`jolt-http` fills the gap: a public, general client with all common methods,
custom headers, query strings, redirects, timeouts, and correct response
framing (Content-Length, chunked, close-delimited).

## Install

Add the git dependency to `deps.edn`:

```clojure
{:deps
 {io.github.cannotkenpute/jolt-http
  {:git/url "https://github.com/cannotkenpute/jolt-http"
   :git/sha "<sha-of-release>"}}}
```

The library depends only on Jolt's standard library (`jolt.socket.native`,
`jolt.ffi`, `jolt.winsock`). For HTTPS it lazy-loads the system OpenSSL
(`libcrypto` + `libssl`) at first use — see [TLS](#tls--https) below.

## Quickstart

```clojure
(require '[jolt-http.client :as http])

;; GET, body decoded as UTF-8
(http/get "https://example.com")
;; => {:status 200 :version "HTTP/1.1" :reason "OK"
;;     :headers {"content-type" "text/html; charset=utf-8" ...}
;;     :body "<!doctype html>..."}

;; POST with a JSON body and custom headers
(http/post "https://httpbin.org/post"
           "{\"hello\":\"world\"}"
           {:headers {"Content-Type" "application/json"}})

;; Query string, byte body, short timeout, no redirects
(http/request {:method :get
               :url "https://api.example.com/search"
               :query-params {:q "a b" :n 2}
               :headers {"Accept" "application/json"}}
              {:timeout-ms 5000
               :follow-redirects false
               :as :bytes})
```

## Server

A minimal blocking HTTP/1.1 server lives in `jolt-http.server` — one thread per
connection, on the same `jolt.socket.native` sockets. Enough for small services
and demos; for production reach for `ring-chez-adapter`.

```clojure
(require '[jolt-http.server :as server])

(server/run-server
  (fn [request]
    {:status 200
     :headers {"Content-Type" "text/plain"}
     :body "hello world"})
  {:host "127.0.0.1" :port 8080})
```

The handler receives `{:method :target :headers :body}` and returns a response
map `{:status :headers :body}`; the server owns `Content-Length` and
`Connection`. A complete runnable example is in `examples/hello_world.clj`:

```bash
jolt -M:examples -m hello-world      # serves "hello world" on http://127.0.0.1:8080
```

## Command line

`jolt-http` can also be compiled to a standalone binary that manages your apps
as background processes:

```bash
jolt-http run hello-world           # start on port 8080 (the default)
jolt-http run hello-world:9090      # start on port 9090, then confirm it is serving
jolt-http stop hello-world          # stop it
jolt-http restart hello-world:9090  # stop, then start on 9090
```

`run` launches `jolt -M:examples -m <name> <port>` from the project directory
(the nearest `deps.edn`/`bb.edn` at or above the current directory, so it works
from any subdirectory), detached, writes the pid to `~/.jolt-http/<name>.pid`
and output to `~/.jolt-http/<name>.log`, then polls the port until the server
accepts connections and prints `✓ <name> is running on http://127.0.0.1:<port>`.
The port defaults to 8080. The jolt binary is resolved from `$JOLT_BIN`,
defaulting to `jolt` on PATH.

Build the binary:

```bash
jolt build -m jolt-http.cli -o jolt-http
```

## API

### `(request req & [opts])`

Sends one HTTP request and returns a response map.

```clojure
(http/request
  {:method :get            ; :get :head :options :delete :post :put :patch (default :get)
   :url "https://..."      ; required, absolute http(s) URL
   :headers {}             ; map of name -> string (or vector of strings)
   :query-params {}        ; map of name -> value, percent-encoded and appended
   :body nil}              ; string or byte array (POST/PUT/PATCH)
  opts)
```

**opts**

| key | default | meaning |
|---|---|---|
| `:timeout-ms` | `30000` | connect + read + write timeout (milliseconds) |
| `:connect-timeout-ms` | `timeout-ms` | connect deadline |
| `:read-timeout-ms` | `timeout-ms` | response read timeout (`SO_RCVTIMEO`) |
| `:follow-redirects` | `true` | follow `Location` on 301/302/303/307/308 |
| `:max-redirects` | `5` | redirect cap |
| `:as` | `:string` | `:string` (UTF-8) or `:bytes` (byte array) |

**Response map**

```clojure
{:version  "HTTP/1.1"
 :status   200
 :reason   "OK"
 :headers  {"content-type" "text/plain" ...}   ; lower-case names, repeats comma-joined
 :body     "..."}                               ; string, or byte array with :as :bytes
```

The library owns `Host`, `Content-Length` and `Connection` (always `close` in
v1 — no keep-alive pooling); passing any of those in `:headers` throws. A
header name or value containing CR or LF is rejected (response-splitting
defense).

### Convenience functions

```clojure
(http/get     url & [opts])
(http/head    url & [opts])
(http/options url & [opts])
(http/delete  url & [opts])
(http/post    url body & [opts])
(http/put     url body & [opts])
(http/patch   url body & [opts])
```

## Redirects

Redirect statuses are `#{301 302 303 307 308}`. Following a 301, 302 or 303
switches the method to GET and drops the body (as browsers and curl do for
POST); 307 and 308 re-send the original method and body. A redirect to an
absolute `http://` or `https://` URL is followed as given.

## TLS / HTTPS

HTTPS runs a verified TLS client over the system OpenSSL, in the same style as
Jolt's own resolver transport:

- The server certificate is verified against the default CA store
  (`VERIFY_PEER` + `SSL_CTX_set_default_verify_paths`), with a hostname check
  (`SSL_set1_host`) and SNI, and TLS is pinned to ≥ 1.2.
- TLS runs against in-memory BIOs — the raw socket fd never reaches OpenSSL.
- `libcrypto` then `libssl` are lazy-loaded on first HTTPS request. The search
  order is: `JOLT_OPENSSL_LIBDIR` (a directory holding both libraries), then
  on macOS the Homebrew OpenSSL paths, then the platform sonames.
- On macOS the system `/usr/lib/libcrypto` is a protected Apple image that
  aborts the process if `dlopen`'d, so it is deliberately never a candidate;
  install OpenSSL via `brew install openssl@3` or set `JOLT_OPENSSL_LIBDIR`.

If the transport cannot load, HTTPS requests throw with a message naming the
remedy.

## Architecture

| namespace | responsibility |
|---|---|
| `jolt-http.client` | public API: `request`, `get`, `post`, …; redirects, body decode |
| `jolt-http.url` | URL parsing, percent-encoding, query-string building, redirect resolution |
| `jolt-http.codec` | HTTP/1.1 request builder + framed response reader |
| `jolt-http.transport` | DNS + non-blocking connect + buffered send/recv over `jolt.socket.native` |
| `jolt-http.tls` | verified OpenSSL TLS client (memory BIOs) |
| `jolt-http.server` | minimal blocking HTTP/1.1 server (accept loop, one future per connection) |
| `jolt-http.cli` | `jolt-http run/stop/restart <name>` process manager (compiles to a binary) |

A connection is a map of closures `{:read! :write! :close!}` (`read!` returns a
byte array or `nil` at EOF), so the codec is transport-agnostic and works over
both plain TCP and TLS.

## Tests

The test suite runs entirely offline — the codec and URL layers are tested
purely, the client is exercised end-to-end against a minimal HTTP/1.1 server
built on `jolt.socket.native`, and `jolt-http.server` is round-trip tested
against the client (so no network or external dependency).

```bash
jolt -M:test -m jolt-http.client-test
```

## Limitations

- Client: no connection reuse/keep-alive pooling (every request sends
  `Connection: close`); no interim (1xx) handling beyond bodyless; no HTTP/2,
  gzip auto-decode, proxy support, or cookie jar.
- Server: minimal and blocking — one thread per connection, no keep-alive, no
  request body framing beyond Content-Length, no TLS. Use `ring-chez-adapter`
  for a production server.

## License

MIT — see [LICENSE](LICENSE).
