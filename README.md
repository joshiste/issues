# PathPatternRequestMatcher races the request thread when headers are written on commit

Spring Boot 4.2.0 (Spring Security 7.2.0, Spring Framework 7.1.0), Java 21+.

`ReproApplication` is the whole application: one security filter chain whose header writer is guarded by a
`PathPatternRequestMatcher`, and one controller that streams a `Flux` as server-sent events.

```
./mvnw test
```

All three tests fail:

| Test | What it shows |
|---|---|
| `PathPatternRequestMatcherTest` | The matcher alone: the parsed path disappears between `hasParsedRequestPath` and `getParsedRequestPath`. |
| `SseHeaderWriterRaceTest` | The full stack with the interleaving pinned by latches; the hooks only decide when each thread proceeds. |
| `SseHeaderWriterStressTest` | No hooks: 20,000 requests to `/stream`; a few get HTTP 500. Tune with `-Drequests=… -Dconcurrency=…`. |
