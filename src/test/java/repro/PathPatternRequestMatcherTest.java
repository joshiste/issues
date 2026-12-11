package repro;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.util.ServletRequestPathUtils;

import static org.assertj.core.api.Assertions.assertThatNoException;

/**
 * The matcher alone: another thread removes the parsed path between the matcher's check and its read.
 */
class PathPatternRequestMatcherTest {

    @Test
    void matches_when_the_parsed_path_is_removed_concurrently() {
        HttpServletRequest request = new MockHttpServletRequest("GET", "/docs/index.html") {
            private boolean firstRead = true;

            @Override
            public Object getAttribute(String name) {
                Object value = super.getAttribute(name);
                if (ServletRequestPathUtils.PATH_ATTRIBUTE.equals(name) && value != null && firstRead) {
                    firstRead = false;
                    // What DispatcherServlet#doService does on the request thread when the dispatch returns.
                    ServletRequestPathUtils.clearParsedRequestPath(this);
                }
                return value;
            }
        };
        ServletRequestPathUtils.parseAndCache(request);

        var matcher = PathPatternRequestMatcher.pathPattern("/docs/**");

        // Fails: IllegalArgumentException: Expected parsed RequestPath in request attribute
        // "org.springframework.web.util.ServletRequestPathUtils.PATH".
        assertThatNoException().isThrownBy(() -> matcher.matches(request));
    }
}
