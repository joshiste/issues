/*
 * Copyright 2026 steadybit GmbH. All rights reserved.
 */

package repro;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.web.util.ServletRequestPathUtils.PATH_ATTRIBUTE;
import static org.springframework.web.util.ServletRequestPathUtils.hasParsedRequestPath;

/**
 * Forces the losing interleaving, so this fails on every run. The hooks in {@link Choreography} only decide when each
 * thread proceeds; every call that matters is Spring's own:
 * <ol>
 * <li>Request thread: the handler has returned the Flux and the emitter is initialized. Emit the first event, whose
 * send runs on the MVC task executor, and wait for step 2.</li>
 * <li>Async thread: the send commits the response, HeaderWriterFilter runs the header writer, and
 * PathPatternRequestMatcher's first read ({@code hasParsedRequestPath}) sees the parsed path. Wait for step 3.</li>
 * <li>Request thread: the dispatch unwinds, and the ServletRequestPathFilter that Spring Security puts in front of
 * FilterChainProxy removes the parsed path.</li>
 * <li>Async thread: the matcher's second read ({@code getParsedRequestPath}) finds the path gone and throws.</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {ReproApplication.class, SseHeaderWriterRaceTest.Choreography.class})
class SseHeaderWriterRaceTest {
    static Sinks.One<ServerSentEvent<String>> firstEvent;
    static CountDownLatch pathCheckedOnAsyncThread;
    static CountDownLatch pathRemovedOnRequestThread;
    static final AtomicReference<Exception> failure = new AtomicReference<>();

    @LocalServerPort
    int port;

    @BeforeEach
    void reset() {
        firstEvent = Sinks.one();
        pathCheckedOnAsyncThread = new CountDownLatch(1);
        pathRemovedOnRequestThread = new CountDownLatch(1);
        failure.set(null);
    }

    @Test
    void stream_opens_when_the_request_thread_unwinds_during_the_first_send() throws Exception {
        var response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/stream-on-cue"))
                        .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(failure.get()).as("exception while sending the first event").isNull();
        assertThat(response.statusCode()).isEqualTo(200);
    }

    @TestConfiguration
    static class Choreography implements WebMvcConfigurer {

        @RestController
        static class StreamOnCueController {
            @GetMapping(path = "/stream-on-cue", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
            Flux<ServerSentEvent<String>> stream() {
                return firstEvent.asMono().flux();
            }
        }

        /** Step 1. Runs on the request thread after the emitter is initialized, before the dispatch unwinds. */
        @Override
        public void addInterceptors(InterceptorRegistry registry) {
            registry.addInterceptor(new AsyncHandlerInterceptor() {
                @Override
                public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
                    firstEvent.tryEmitValue(ServerSentEvent.builder("hello").build());
                    await(pathCheckedOnAsyncThread);
                }
            }).addPathPatterns("/stream-on-cue");
        }

        /**
         * Step 2. Outermost filter, so HeaderWriterFilter hands this request wrapper to the header writers. Pauses the
         * async thread right after the matcher's first read of the parsed path.
         */
        @Bean
        FilterRegistrationBean<Filter> pauseAsyncThreadAfterFirstRead() {
            return filter(Ordered.HIGHEST_PRECEDENCE, (request, response, chain) -> {
                var requestThread = Thread.currentThread();
                chain.doFilter(new HttpServletRequestWrapper((HttpServletRequest) request) {
                    @Override
                    public Object getAttribute(String name) {
                        var value = super.getAttribute(name);
                        if (PATH_ATTRIBUTE.equals(name) && Thread.currentThread() != requestThread
                                && pathCheckedOnAsyncThread.getCount() > 0) {
                            pathCheckedOnAsyncThread.countDown();
                            await(pathRemovedOnRequestThread);
                        }
                        return value;
                    }
                }, response);
            });
        }

        /** Step 3. Just outside the security filter chain, so it runs after ServletRequestPathFilter removed the path. */
        @Bean
        FilterRegistrationBean<Filter> resumeAsyncThreadAfterRemoval() {
            return filter(SecurityFilterProperties.DEFAULT_FILTER_ORDER - 1, (request, response, chain) -> {
                chain.doFilter(request, response);
                if (!hasParsedRequestPath(request)) {
                    pathRemovedOnRequestThread.countDown();
                }
            });
        }

        /** Step 4 ends in "Failed to send"; record it for the assertion. */
        @Bean
        HandlerExceptionResolver recordFailure() {
            return (request, response, handler, ex) -> {
                failure.compareAndSet(null, ex);
                return null;
            };
        }

        private static FilterRegistrationBean<Filter> filter(int order, Filter filter) {
            var registration = new FilterRegistrationBean<>(filter);
            registration.setOrder(order);
            return registration;
        }

        private static void await(CountDownLatch latch) {
            try {
                if (!latch.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("The other thread never reached its step");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
