package repro;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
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
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.util.ServletRequestPathUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The full stack, with the interleaving pinned down by latches. The hooks only decide when each thread proceeds;
 * every call that matters is Spring's own:
 * <ol>
 * <li>request thread: the handler returns a Flux, ResponseBodyEmitterReturnValueHandler initializes the emitter;
 * an interceptor then emits the first element, whose send runs on the MVC task executor</li>
 * <li>async thread: the send commits the response, HeaderWriterFilter runs the header writer, and
 * PathPatternRequestMatcher's hasParsedRequestPath sees the parsed path</li>
 * <li>request thread: the dispatch unwinds; the ServletRequestPathFilter that Spring Security puts in front of
 * FilterChainProxy removes the parsed path in its finally block</li>
 * <li>async thread: getParsedRequestPath finds it gone and throws</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = {ReproApplication.class, SseHeaderWriterRaceTest.Hooks.class})
class SseHeaderWriterRaceTest {
    static final AtomicReference<Sinks.Many<ServerSentEvent<String>>> SINK = new AtomicReference<>();
    static final AtomicReference<Exception> FAILURE = new AtomicReference<>();
    static volatile CountDownLatch checked;
    static volatile CountDownLatch removed;

    @LocalServerPort
    int port;

    @BeforeEach
    void reset() {
        checked = new CountDownLatch(1);
        removed = new CountDownLatch(1);
        FAILURE.set(null);
    }

    @Test
    void first_event_sent_while_dispatch_returns() throws Exception {
        var response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/controlled"))
                        .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE).build(),
                HttpResponse.BodyHandlers.ofString());

        System.out.println("status=" + response.statusCode() + " failure=" + FAILURE.get());
        assertThat(FAILURE.get()).as("exception raised while sending the first event").isNull();
        assertThat(response.statusCode()).isEqualTo(200);
    }

    @TestConfiguration
    static class Hooks implements WebMvcConfigurer {

        @RestController
        static class ControlledController {
            @GetMapping(path = "/controlled", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
            Flux<ServerSentEvent<String>> controlled() {
                Sinks.Many<ServerSentEvent<String>> sink = Sinks.many().unicast().onBackpressureBuffer();
                SINK.set(sink);
                return sink.asFlux();
            }
        }

        @Override
        public void addInterceptors(InterceptorRegistry registry) {
            registry.addInterceptor(new AsyncHandlerInterceptor() {
                @Override
                public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
                    var sink = SINK.getAndSet(null);
                    if (sink != null) {
                        sink.tryEmitNext(ServerSentEvent.builder("hello").build());
                        sink.tryEmitComplete();
                        checked.await(5, TimeUnit.SECONDS);
                    }
                }
            });
        }

        /** Outside the security filter chain, so HeaderWriterFilter hands this wrapper to the header writers. */
        @Bean
        FilterRegistrationBean<OncePerRequestFilter> pauseAfterCheck() {
            var filter = new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
                    var requestThread = Thread.currentThread();
                    chain.doFilter(new HttpServletRequestWrapper(request) {
                        private boolean firstAsyncRead = true;

                        @Override
                        public Object getAttribute(String name) {
                            Object value = super.getAttribute(name);
                            if (ServletRequestPathUtils.PATH_ATTRIBUTE.equals(name) && value != null
                                    && Thread.currentThread() != requestThread && firstAsyncRead) {
                                firstAsyncRead = false;
                                checked.countDown();
                                try {
                                    removed.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            return value;
                        }
                    }, response);
                }
            };
            var registration = new FilterRegistrationBean<OncePerRequestFilter>(filter);
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
            return registration;
        }

        /**
         * Between this test's wrapper and the security filter chain: runs right after the ServletRequestPathFilter that
         * Spring Security puts in front of FilterChainProxy has removed the parsed path.
         */
        @Bean
        FilterRegistrationBean<OncePerRequestFilter> signalRemoval() {
            var filter = new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
                    chain.doFilter(request, response);
                    if (!ServletRequestPathUtils.hasParsedRequestPath(request)) {
                        removed.countDown();
                    }
                }
            };
            var registration = new FilterRegistrationBean<OncePerRequestFilter>(filter);
            registration.setOrder(SecurityFilterProperties.DEFAULT_FILTER_ORDER - 1);
            return registration;
        }

        @Bean
        HandlerExceptionResolver recordFailure() {
            return new RecordingResolver();
        }
    }

    static class RecordingResolver implements HandlerExceptionResolver, Ordered {
        @Override
        public org.springframework.web.servlet.ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
            FAILURE.compareAndSet(null, ex);
            return null;
        }

        @Override
        public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE;
        }
    }
}
