package unirag.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import unirag.UniRagProperties;

/**
 * Einfacher Zugangsschutz für /api/**: Header "X-Access-Token" oder Parameter "t"
 * (für PDF-Links). Die Web-App selbst (HTML/JS) enthält keine Daten und ist frei.
 */
@Component
public class AccessTokenFilter extends OncePerRequestFilter {

    private final byte[] token;

    public AccessTokenFilter(UniRagProperties props) {
        String t = props.accessToken();
        this.token = (t == null || t.isBlank()) ? null : t.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return token == null || !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String given = req.getHeader("X-Access-Token");
        if (given == null) {
            given = req.getParameter("t");
        }
        if (given != null && MessageDigest.isEqual(token, given.getBytes(StandardCharsets.UTF_8))) {
            chain.doFilter(req, res);
        } else {
            res.sendError(HttpServletResponse.SC_UNAUTHORIZED);
        }
    }
}
