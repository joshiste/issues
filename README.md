# PathPatternRequestMatcher races the request thread when headers are written on commit

Spring Boot 4.2.0 (Spring Security 7.2.0, Spring Framework 7.1.0), Java 21+.

`ReproApplication` is the whole application: one security filter chain whose header writer is guarded by a
`PathPatternRequestMatcher`, and one controller that streams a `Flux` as server-sent events.

## With the tests

```
./mvnw test
```

All three tests fail, and all three show the same bug. `PathPatternRequestMatcher#getPathContainer` reads the
parsed request path twice (`hasParsedRequestPath`, then `getParsedRequestPath`). Meanwhile the request thread
removes the path in the `ServletRequestPathFilter` that Spring Security puts in front of `FilterChainProxy`.

| Test | What it shows |
|---|---|
| `PathPatternRequestMatcherTest` | The matcher alone: the parsed path disappears between the two reads. |
| `SseHeaderWriterRaceTest` | The full stack, failing on every run: latches force the losing interleaving. The hooks only decide when each thread proceeds; every call that matters is Spring's own. |
| `SseHeaderWriterStressTest` | The full stack with no hooks, so the failure is not an artifact of the latches: 20,000 requests to `/stream`, a few get HTTP 500. Tune with `-Drequests=… -Dconcurrency=…`. |

## Without the tests

Start the application:

```
./mvnw spring-boot:run
```

In a second shell, send many requests to `/stream`. With ApacheBench, failures show up as `Non-2xx responses`:

```
ab -n 20000 -c 16 -H 'Accept: text/event-stream' http://127.0.0.1:8080/stream
```

With curl alone, which is slower because every request starts a process:

```
seq 20000 | xargs -P 16 -I{} curl -s -o /dev/null -w '%{http_code}\n' \
  -H 'Accept: text/event-stream' http://127.0.0.1:8080/stream | sort | uniq -c
```

Each failed request logs `IllegalArgumentException: Expected parsed RequestPath in request attribute
"org.springframework.web.util.ServletRequestPathUtils.PATH"` in the application's output. The window is a few
microseconds wide, so how many requests fail depends on the machine. On an Apple M1 Max, `ab` hit 2 of
20,000 in 7 seconds and the curl loop hit 1 of 20,000 in 70 seconds.
