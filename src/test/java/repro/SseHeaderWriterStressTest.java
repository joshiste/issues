package repro;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * No hooks: the plain application from ReproApplication, requested many times. The race window is a few
 * microseconds, so only a small share of requests fail, and how many depends on the machine.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = ReproApplication.class)
class SseHeaderWriterStressTest {
    static final int REQUESTS = Integer.getInteger("requests", 20_000);
    static final int CONCURRENCY = Integer.getInteger("concurrency", 16);

    @LocalServerPort
    int port;

    @Test
    void every_stream_opens() throws Exception {
        var client = HttpClient.newBuilder().executor(Executors.newFixedThreadPool(CONCURRENCY)).build();
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/stream"))
                .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE).build();
        Map<Integer, AtomicInteger> statuses = new ConcurrentHashMap<>();
        try (var pool = Executors.newFixedThreadPool(CONCURRENCY)) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < REQUESTS; i++) {
                futures.add(pool.submit(() -> {
                    var status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                    statuses.computeIfAbsent(status, s -> new AtomicInteger()).incrementAndGet();
                    return null;
                }));
            }
            for (var future : futures) {
                future.get();
            }
        }
        System.out.println("statuses after " + REQUESTS + " requests: " + statuses);
        assertThat(statuses.keySet()).containsOnly(200);
    }
}
