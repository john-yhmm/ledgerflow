package io.ledgerflow;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Limits the body of an operator request before it is parsed. Limits such as 100 items in an order are checked only after
 * the whole body is in memory, so without this one large request could fill the heap and stop webhook intake too.
 * Webhooks have a smaller limit of their own.
 *
 * <p>Runs after authentication: a caller without a password learns nothing from it.
 */
@Component
class OperatorRequestLimit extends OncePerRequestFilter {

    /** The largest real body, an order of 100 items with long Thai descriptions sent as escapes, has about 130 KB. */
    static final int LARGEST_BODY = 256 * 1024;

    private static final byte[] TOO_LARGE = """
            {"status": 413, "title": "Content Too Large", "detail": "A request may have at most 262144 bytes.",\
             "code": "REQUEST_TOO_LARGE"}""".getBytes(StandardCharsets.UTF_8);

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > LARGEST_BODY) {
            response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            response.setContentType("application/problem+json");
            response.getOutputStream().write(TOO_LARGE);
            return;
        }
        // Without a length, for example when it is sent in chunks: reading stops at the limit and parsing fails.
        chain.doFilter(new Limited(request), response);
    }

    private static final class Limited extends HttpServletRequestWrapper {

        Limited(HttpServletRequest request) {
            super(request);
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            var body = super.getInputStream();
            return new ServletInputStream() {
                private long read;

                @Override
                public int read() throws IOException {
                    var next = body.read();
                    if (next >= 0 && ++read > LARGEST_BODY) {
                        throw new IOException("The request is larger than " + LARGEST_BODY + " bytes");
                    }
                    return next;
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    var count = body.read(buffer, offset, length);
                    if (count > 0 && (read += count) > LARGEST_BODY) {
                        throw new IOException("The request is larger than " + LARGEST_BODY + " bytes");
                    }
                    return count;
                }

                @Override
                public boolean isFinished() {
                    return body.isFinished();
                }

                @Override
                public boolean isReady() {
                    return body.isReady();
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    body.setReadListener(listener);
                }
            };
        }
    }
}
