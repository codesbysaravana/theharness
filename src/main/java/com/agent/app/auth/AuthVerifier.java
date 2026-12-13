package com.agent.app.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

public class AuthVerifier {

    public record AuthPrincipal(String userId, String sid, String email) {}

    public static final class AuthException extends RuntimeException {
        private final int statusCode;

        public AuthException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }

        public int statusCode() {
            return statusCode;
        }
    }

    private record CachedValidation(AuthPrincipal principal, Instant validUntil) {}

    private static final Executor VIRTUAL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final Duration DEFAULT_CACHE_TTL = Duration.ofSeconds(30);
    private static final Map<String, String> JWT_TO_JCA_ALG = Map.of(
            "HS256", "HmacSHA256",
            "HS384", "HmacSHA384",
            "HS512", "HmacSHA512"
    );

    private final byte[] jwtSecretBytes;
    private final URI validateUri;
    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final Duration cacheTtl;
    private final ConcurrentHashMap<String, CachedValidation> sessionCache = new ConcurrentHashMap<>();

    public AuthVerifier(String jwtSecret, String authServiceBaseUrl) {
        this(
                jwtSecret,
                URI.create(Objects.requireNonNull(authServiceBaseUrl, "authServiceBaseUrl must not be null")
                        .replaceAll("/+$", "") + "/validate"),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                DEFAULT_CACHE_TTL
        );
    }

    AuthVerifier(String jwtSecret, URI validateUri, HttpClient httpClient, Duration cacheTtl) {
        if (jwtSecret == null || jwtSecret.isBlank()) {
            throw new IllegalStateException("JWT_SECRET is not set");
        }
        byte[] bytes = jwtSecret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalStateException("JWT_SECRET must be at least 32 bytes");
        }
        this.jwtSecretBytes = bytes;
        this.validateUri = Objects.requireNonNull(validateUri, "validateUri must not be null");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.cacheTtl = Objects.requireNonNull(cacheTtl, "cacheTtl must not be null");
        this.mapper = new ObjectMapper();
    }

    public CompletableFuture<AuthPrincipal> verifyAsync(String authHeader) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return verify(authHeader);
            } catch (AuthException e) {
                throw new CompletionException(e);
            } catch (Exception e) {
                throw new CompletionException(new AuthException(503, "Authentication service unavailable"));
            }
        }, VIRTUAL_EXECUTOR);
    }

    public AuthPrincipal verify(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            throw new AuthException(401, "Bearer token required");
        }
        String token = authHeader.substring(7).trim();
        if (token.isBlank()) {
            throw new AuthException(401, "Bearer token required");
        }

        AuthPrincipal localPrincipal = verifyJwtLocally(token);

        if (!cacheTtl.isZero() && !cacheTtl.isNegative()) {
            CachedValidation cached = sessionCache.get(localPrincipal.sid());
            if (cached != null && Instant.now().isBefore(cached.validUntil())) {
                return cached.principal();
            }
            if (cached != null) {
                sessionCache.remove(localPrincipal.sid(), cached);
            }
        }

        AuthPrincipal validated = callValidateEndpoint(token, localPrincipal);
        if (!cacheTtl.isZero() && !cacheTtl.isNegative()) {
            sessionCache.put(validated.sid(), new CachedValidation(validated, Instant.now().plus(cacheTtl)));
        }
        return validated;
    }

    private AuthPrincipal verifyJwtLocally(String token) {
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            throw new AuthException(401, "Invalid or expired token");
        }

        try {
            byte[] headerBytes = Base64.getUrlDecoder().decode(parts[0]);
            JsonNode header = mapper.readTree(headerBytes);
            String alg = header.path("alg").asText("");
            String jcaAlg = JWT_TO_JCA_ALG.get(alg);
            if (jcaAlg == null) {
                throw new AuthException(401, "Unsupported token algorithm");
            }

            byte[] expectedSig = computeHmac(jcaAlg, parts[0] + "." + parts[1]);
            byte[] actualSig = Base64.getUrlDecoder().decode(parts[2]);
            if (!MessageDigest.isEqual(expectedSig, actualSig)) {
                throw new AuthException(401, "Invalid or expired token");
            }

            byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
            JsonNode claims = mapper.readTree(payloadBytes);
            long exp = claims.path("exp").asLong(0L);
            if (exp <= Instant.now().getEpochSecond()) {
                throw new AuthException(401, "Invalid or expired token");
            }

            String userId = claims.path("userId").asText("");
            String sid = claims.path("sid").asText("");
            String email = claims.path("sub").asText(null);
            if (userId.isBlank() || sid.isBlank()) {
                throw new AuthException(401, "Invalid token payload");
            }
            return new AuthPrincipal(userId, sid, email);
        } catch (AuthException e) {
            throw e;
        } catch (Exception e) {
            throw new AuthException(401, "Invalid or expired token");
        }
    }

    private byte[] computeHmac(String jcaAlg, String signingInput) throws Exception {
        Mac mac = Mac.getInstance(jcaAlg);
        mac.init(new SecretKeySpec(jwtSecretBytes, jcaAlg));
        return mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
    }

    private AuthPrincipal callValidateEndpoint(String token, AuthPrincipal localPrincipal) {
        HttpResponse<String> response;
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(validateUri)
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .build();
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AuthException(503, "Authentication service unavailable");
        } catch (Exception e) {
            throw new AuthException(503, "Authentication service unavailable");
        }

        if (response.statusCode() == 401) {
            sessionCache.remove(localPrincipal.sid());
            String reason = extractReason(response.body(), "Session expired or revoked");
            throw new AuthException(401, reason);
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new AuthException(503, "Authentication service unavailable");
        }

        try {
            JsonNode body = mapper.readTree(response.body());
            if (!body.path("valid").asBoolean(false)) {
                sessionCache.remove(localPrincipal.sid());
                throw new AuthException(401, extractReason(response.body(), "Session expired or revoked"));
            }
            String userId = body.path("userId").asText(localPrincipal.userId());
            String sid = body.path("sid").asText(localPrincipal.sid());
            String email = body.path("email").asText(localPrincipal.email());
            if (userId == null || userId.isBlank()) {
                throw new AuthException(401, "Invalid validation response");
            }
            return new AuthPrincipal(userId, sid, email);
        } catch (AuthException e) {
            throw e;
        } catch (Exception e) {
            throw new AuthException(503, "Authentication service unavailable");
        }
    }

    private String extractReason(String body, String fallback) {
        try {
            String reason = mapper.readTree(body).path("reason").asText("");
            return reason.isBlank() ? fallback : reason;
        } catch (Exception e) {
            return fallback;
        }
    }
}
