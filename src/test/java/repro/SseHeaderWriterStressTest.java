/*
 * Copyright 2026 steadybit GmbH. All rights reserved.
 */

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
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * No hooks: many requests to the plain {@code /stream} endpoint of ReproApplication. The race window is a few
 * microseconds wide, so only a few requests fail, and how many depends on the machine.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = ReproApplication.class)
class SseHeaderWriterStressTest {
    static final int REQUESTS = Integer.getInteger("requests", 20_000);
    static final int CONCURRENCY = Integer.getInteger("concurrency", 16);

    @LocalServerPort
    int port;

    @Test
    void every_stream_opens() throws Exception {
        var client = HttpClient.newHttpClient();
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/stream"))
                .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE).build();

        var responses = new ArrayList<Future<Integer>>();
        try (var pool = Executors.newFixedThreadPool(CONCURRENCY)) {
            for (var i = 0; i < REQUESTS; i++) {
                responses.add(pool.submit(() -> client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()));
            }
        }

        var requestsByStatus = new TreeMap<Integer, Integer>();
        for (var response : responses) {
            requestsByStatus.merge(response.get(), 1, Integer::sum);
        }
        assertThat(requestsByStatus).as("requests by HTTP status").containsOnlyKeys(200);
    }
}
