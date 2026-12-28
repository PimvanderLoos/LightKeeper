package nl.pim16aap2.lightkeeper.provisioning;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.System.Logger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SpigotDownloadsClientTest
{
    private static final String SAMPLE_SHA256 =
        "6b3bf3238be93f5fbb34312cf3451e749247689aa1936d705c4531b5533e5a5f";
    private static final String SAMPLE_DOWNLOAD_URL =
        "https://github.com/SpigotMC/BuildTools/releases/download/build/b203/BuildTools.jar";

    @ParameterizedTest
    @ValueSource(strings = {"1.21.11", "26.3"})
    void resolveBuild_shouldResolveBuildIdentityDownloadUriAndSha256(String version)
        throws Exception
    {
        // setup
        final String payload = releaseJson(
            "build/b203",
            SAMPLE_DOWNLOAD_URL,
            "\"SHA256:" + SAMPLE_SHA256.toUpperCase(Locale.ROOT) + "\""
        );
        final Logger log = mock();

        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(200, payload))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                log,
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute
            final SpigotBuildMetadata metadata = client.resolveBuild(version);

            // verify
            assertThat(metadata.minecraftVersion()).isEqualTo(version);
            assertThat(metadata.buildToolsUri()).isEqualTo(URI.create(SAMPLE_DOWNLOAD_URL));
            assertThat(metadata.buildToolsIdentity()).isEqualTo("spigot-buildtools-build-203");
            assertThat(metadata.buildToolsSha256()).isEqualTo(SAMPLE_SHA256);

            final Headers requestHeaders = fixtureServer.singleRequestHeaders();
            assertThat(requestHeaders.getFirst("User-Agent")).isEqualTo("LightKeeper/Test");
            assertThat(requestHeaders.getFirst("Accept")).isEqualTo("application/vnd.github+json");
            assertThat(requestHeaders.getFirst("X-GitHub-Api-Version")).isEqualTo("2022-11-28");
            assertThat(requestHeaders.getFirst("Authorization")).isNull();
        }
    }

    @Test
    void resolveBuild_shouldUseSupportedVersionForLatestSupported()
        throws Exception
    {
        // setup
        final String payload = releaseJson("build/b203", SAMPLE_DOWNLOAD_URL, "\"sha256:" + SAMPLE_SHA256 + "\"");
        final Logger log = mock();

        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(200, payload))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                log,
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute
            final SpigotBuildMetadata metadata = client.resolveBuild("latest-supported");

            // verify
            assertThat(metadata.minecraftVersion()).isEqualTo("1.21.11");
            assertThat(metadata.buildToolsUri()).isEqualTo(URI.create(SAMPLE_DOWNLOAD_URL));
            assertThat(metadata.buildToolsIdentity()).isEqualTo("spigot-buildtools-build-203");
            assertThat(metadata.buildToolsSha256()).isEqualTo(SAMPLE_SHA256);
        }
    }

    @Test
    void resolveBuild_shouldFallbackToTagIdentityWhenTagDoesNotMatchBuildPattern()
        throws Exception
    {
        // setup
        final String payload = releaseJson("  release-2026-04  ", SAMPLE_DOWNLOAD_URL, null);

        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(200, payload))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute
            final SpigotBuildMetadata metadata = client.resolveBuild("1.21.11");

            // verify
            assertThat(metadata.buildToolsIdentity()).isEqualTo("spigot-buildtools-tag-release-2026-04");
            assertThat(metadata.buildToolsSha256()).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "\"\"", "\"   \""})
    void resolveBuild_shouldReturnNullSha256WhenDigestIsNullOrBlank(String digestJson)
        throws Exception
    {
        // setup
        final String payload = releaseJson("build/b203", SAMPLE_DOWNLOAD_URL, digestJson);

        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(200, payload))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute
            final SpigotBuildMetadata metadata = client.resolveBuild("1.21.11");

            // verify
            assertThat(metadata.buildToolsSha256()).isNull();
        }
    }

    @Test
    void resolveBuild_shouldIgnoreUnknownDigestAlgorithmAndLogWarning()
        throws Exception
    {
        // setup
        final String payload = releaseJson("build/b203", SAMPLE_DOWNLOAD_URL, "\"sha512:abcdef\"");
        final Logger log = mock();

        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(200, payload))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                log,
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute
            final SpigotBuildMetadata metadata = client.resolveBuild("1.21.11");

            // verify
            assertThat(metadata.buildToolsSha256()).isNull();

            verify(log).log(eq(Logger.Level.WARNING), contains("Ignoring unsupported BuildTools digest format"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "sha256:",
        "sha256:1234",
        "sha256:zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz",
        "sha256: 6b3bf3238be93f5fbb34312cf3451e749247689aa1936d705c4531b5533e5a5f"
    })
    void resolveBuild_shouldThrowExceptionWhenSha256DigestIsMalformed(String malformedDigest)
        throws Exception
    {
        // setup
        final String payload = releaseJson("build/b203", SAMPLE_DOWNLOAD_URL, "\"" + malformedDigest + "\"");

        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(200, payload))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute + verify
            assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining("invalid SHA-256 digest");
        }
    }

    @Test
    void resolveBuild_shouldSendBearerTokenWhenGithubTokenIsConfigured()
        throws Exception
    {
        // setup
        final String payload = releaseJson("build/b203", SAMPLE_DOWNLOAD_URL, null);

        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(200, payload))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                "  test-token-value  "
            );

            // execute
            final SpigotBuildMetadata metadata = client.resolveBuild("1.21.11");

            // verify
            assertThat(metadata.buildToolsIdentity()).isEqualTo("spigot-buildtools-build-203");
            assertThat(fixtureServer.singleRequestHeaders().getFirst("Authorization"))
                .isEqualTo("Bearer test-token-value");
        }
    }

    @Test
    void resolveBuild_shouldOmitAuthorizationHeaderWhenGithubTokenIsBlank()
        throws Exception
    {
        // setup
        final String payload = releaseJson("build/b203", SAMPLE_DOWNLOAD_URL, null);

        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(200, payload))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                "   "
            );

            // execute
            client.resolveBuild("1.21.11");

            // verify
            assertThat(fixtureServer.singleRequestHeaders().getFirst("Authorization")).isNull();
        }
    }

    @Test
    void resolveBuild_shouldRetainAuthorizationHeaderOnSameOriginRedirect()
        throws Exception
    {
        // setup
        final String payload = releaseJson("build/b203", SAMPLE_DOWNLOAD_URL, null);

        try (HttpFixtureServer fixtureServer = new HttpFixtureServer())
        {
            fixtureServer.addRedirect("/metadata", 302, "/releases/latest");
            fixtureServer.addJson("/releases/latest", 200, payload, Map.of());
            fixtureServer.start();

            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                "same-origin-token"
            );

            // execute
            final SpigotBuildMetadata metadata = client.resolveBuild("1.21.11");

            // verify
            assertThat(metadata.buildToolsIdentity()).isEqualTo("spigot-buildtools-build-203");
            assertThat(fixtureServer.recordedHeaders()).hasSize(2);
            assertThat(fixtureServer.recordedHeaders().get(0).getFirst("Authorization"))
                .isEqualTo("Bearer same-origin-token");
            assertThat(fixtureServer.recordedHeaders().get(1).getFirst("Authorization"))
                .isEqualTo("Bearer same-origin-token");
        }
    }

    @Test
    void resolveBuild_shouldNotForwardAuthorizationHeaderOnCrossOriginRedirect()
        throws Exception
    {
        // setup
        final String payload = releaseJson("build/b203", SAMPLE_DOWNLOAD_URL, null);

        try (HttpFixtureServer originServer = new HttpFixtureServer();
             HttpFixtureServer targetServer = new HttpFixtureServer())
        {
            targetServer.addJson("/target", 200, payload, Map.of());
            targetServer.start();

            originServer.addRedirect("/metadata", 302, targetServer.uri("/target").toString());
            originServer.start();

            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                originServer.uri("/metadata"),
                "secret-origin-token"
            );

            // execute
            final SpigotBuildMetadata metadata = client.resolveBuild("1.21.11");

            // verify
            assertThat(metadata.buildToolsIdentity()).isEqualTo("spigot-buildtools-build-203");
            assertThat(originServer.singleRequestHeaders().getFirst("Authorization"))
                .isEqualTo("Bearer secret-origin-token");
            assertThat(targetServer.singleRequestHeaders().getFirst("Authorization")).isNull();
        }
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenRedirectLimitIsExceeded()
        throws Exception
    {
        // setup
        try (HttpFixtureServer fixtureServer = new HttpFixtureServer())
        {
            fixtureServer.addRedirect("/metadata", 302, "/metadata");
            fixtureServer.start();

            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute + verify
            assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining("exceeded maximum of 5 redirects");
        }
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenRedirectUsesUnsupportedScheme()
        throws Exception
    {
        // setup
        try (HttpFixtureServer fixtureServer = new HttpFixtureServer())
        {
            fixtureServer.addRedirect("/metadata", 302, "file:///tmp/BuildTools.json");
            fixtureServer.start();

            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute + verify
            assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining("must use http or https");
        }
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenTagNameIsMissing()
        throws Exception
    {
        // setup
        final String payload = """
            {
              "assets": [
                {
                  "name": "BuildTools.jar",
                  "browser_download_url": "%s"
                }
              ]
            }
            """.formatted(SAMPLE_DOWNLOAD_URL);

        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(200, payload))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute + verify
            assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining("BuildTools release tag");
        }
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenBuildToolsAssetIsMissing()
        throws Exception
    {
        // setup
        final String payload = """
            {
              "tag_name": "build/b203",
              "assets": [
                {
                  "name": "BuildTools.jar.sha256",
                  "browser_download_url": "%s"
                }
              ]
            }
            """.formatted(SAMPLE_DOWNLOAD_URL + ".sha256");

        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(200, payload))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute + verify
            assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining("BuildTools.jar");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "   ",
        "https://github.com/SpigotMC/BuildTools/invalid url.jar",
        "file:///tmp/BuildTools.jar",
        "https:///missing-host/BuildTools.jar"
    })
    void resolveBuild_shouldThrowExceptionWhenAssetDownloadUrlIsInvalid(String downloadUrl)
        throws Exception
    {
        // setup
        final String payload = releaseJson("build/b203", downloadUrl, null);

        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(200, payload))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute + verify
            assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining("download URL");
        }
    }

    @Test
    void resolveBuild_shouldReportActionableRateLimitErrorOnHttp403HeaderWithoutLeakingToken()
        throws Exception
    {
        // setup
        final String secretToken = "ghp_super_secret_token_should_never_leak";
        try (HttpFixtureServer fixtureServer = new HttpFixtureServer())
        {
            fixtureServer.addJson(
                "/metadata",
                403,
                "{\"message\":\"Forbidden\"}",
                Map.of("X-RateLimit-Remaining", "0")
            );
            fixtureServer.start();

            final URI metadataUri = fixtureServer.uri("/metadata");
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                metadataUri,
                secretToken
            );

            // execute + verify
            assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining(metadataUri.toString())
                .hasMessageContaining("status 403")
                .hasMessageContaining("GITHUB_TOKEN")
                .hasMessageContaining("GH_TOKEN")
                .hasMessageContaining("GITHUB_TOKEN: ${{ github.token }}")
                .hasMessageNotContaining(secretToken);
        }
    }

    @Test
    void resolveBuild_shouldReportActionableRateLimitErrorOnHttp429WithoutLeakingToken()
        throws Exception
    {
        // setup
        final String secretToken = "ghp_another_secret_token_value";
        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(429, "{\"message\":\"Too many requests\"}"))
        {
            final URI metadataUri = fixtureServer.uri("/metadata");
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                metadataUri,
                secretToken
            );

            // execute + verify
            assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining(metadataUri.toString())
                .hasMessageContaining("status 429")
                .hasMessageContaining("GITHUB_TOKEN")
                .hasMessageContaining("GH_TOKEN")
                .hasMessageNotContaining(secretToken);
        }
    }

    @Test
    void resolveBuild_shouldReportActionableRateLimitErrorOnHttp403BodyMessage()
        throws Exception
    {
        // setup
        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(
            403,
            "{\"message\":\"API rate limit exceeded for 127.0.0.1\"}"
        ))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute + verify
            assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining("rate limited")
                .hasMessageContaining("GITHUB_TOKEN");
        }
    }

    @Test
    void resolveBuild_shouldThrowGenericStatusErrorOnNonRateLimitHttp403()
        throws Exception
    {
        // setup
        try (HttpFixtureServer fixtureServer = new HttpFixtureServer())
        {
            fixtureServer.addJson(
                "/metadata",
                403,
                "{\"message\":\"Resource not accessible by integration\"}",
                Map.of("X-RateLimit-Remaining", "42")
            );
            fixtureServer.start();

            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute + verify
            assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining("failed with status 403")
                .hasMessageNotContaining("rate limited");
        }
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenMetadataRequestReturnsNonSuccessStatus()
        throws Exception
    {
        // setup
        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(503, "{\"status\":\"down\"}"))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute + verify
            assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining("failed with status 503");
        }
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenMetadataPayloadIsInvalidJson()
        throws Exception
    {
        // setup
        try (HttpFixtureServer fixtureServer = HttpFixtureServer.json(200, "{ not-json "))
        {
            final SpigotDownloadsClient client = new SpigotDownloadsClient(
                mock(),
                "LightKeeper/Test",
                fixtureServer.uri("/metadata"),
                null
            );

            // execute + verify
            assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining("Failed to parse BuildTools metadata response");
        }
    }

    @Test
    void resolveGitHubToken_shouldPreferGithubTokenOverGhToken()
    {
        // setup
        final Map<String, String> environment = Map.of(
            "GITHUB_TOKEN", "  primary-github-token  ",
            "GH_TOKEN", "fallback-gh-token"
        );

        // execute
        final String resolvedToken = SpigotDownloadsClient.resolveGitHubToken(environment::get);

        // verify
        assertThat(resolvedToken).isEqualTo("primary-github-token");
    }

    @Test
    void resolveGitHubToken_shouldFallbackToGhTokenWhenGithubTokenIsAbsent()
    {
        // setup
        final Map<String, String> environment = Map.of(
            "GH_TOKEN", "  fallback-gh-token  "
        );

        // execute
        final String resolvedToken = SpigotDownloadsClient.resolveGitHubToken(environment::get);

        // verify
        assertThat(resolvedToken).isEqualTo("fallback-gh-token");
    }

    @Test
    void resolveGitHubToken_shouldFallbackToGhTokenWhenGithubTokenIsBlank()
    {
        // setup
        final Map<String, String> environment = Map.of(
            "GITHUB_TOKEN", "   ",
            "GH_TOKEN", "fallback-gh-token"
        );

        // execute
        final String resolvedToken = SpigotDownloadsClient.resolveGitHubToken(environment::get);

        // verify
        assertThat(resolvedToken).isEqualTo("fallback-gh-token");
    }

    @Test
    void resolveGitHubToken_shouldReturnNullWhenBothTokensAreAbsent()
    {
        // setup
        final Map<String, String> environment = Map.of();

        // execute
        final String resolvedToken = SpigotDownloadsClient.resolveGitHubToken(environment::get);

        // verify
        assertThat(resolvedToken).isNull();
    }

    @Test
    void resolveGitHubToken_shouldReturnNullWhenBothTokensAreBlank()
    {
        // setup
        final Map<String, String> environment = Map.of(
            "GITHUB_TOKEN", "   ",
            "GH_TOKEN", "  \t "
        );

        // execute
        final String resolvedToken = SpigotDownloadsClient.resolveGitHubToken(environment::get);

        // verify
        assertThat(resolvedToken).isNull();
    }

    @Test
    void constructor_shouldThrowExceptionWhenUserAgentIsBlank()
    {
        // execute + verify
        assertThatThrownBy(() -> new SpigotDownloadsClient(
            mock(),
            "   ",
            URI.create("https://example.invalid/releases/latest"),
            null
        ))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("non-empty BuildTools User-Agent");
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenRequestedVersionIsBlank()
    {
        // setup
        final SpigotDownloadsClient client = new SpigotDownloadsClient(
            mock(),
            "LightKeeper/Test",
            URI.create("https://example.invalid/releases/latest"),
            null
        );

        // execute + verify
        assertThatThrownBy(() -> client.resolveBuild("   "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("requestedVersion may not be blank");
    }

    @ParameterizedTest
    @ValueSource(strings = {"26.1.2", "26.3-255"})
    void resolveBuild_shouldThrowExceptionWhenVersionIsUnsupported(String selector)
    {
        // setup
        final SpigotDownloadsClient client = new SpigotDownloadsClient(
            mock(),
            "LightKeeper/Test",
            URI.create("https://example.invalid/releases/latest"),
            null
        );

        // execute + verify
        assertThatThrownBy(() -> client.resolveBuild(selector))
            .isInstanceOf(ProvisioningException.class)
            .hasMessageContaining("Unsupported Spigot version")
            .hasMessageContaining("1.21.11");
    }

    private static String releaseJson(String tagName, String downloadUrl, @Nullable String digestFieldJson)
    {
        final String digestEntry = digestFieldJson == null
            ? ""
            : ",\n      \"digest\": " + digestFieldJson;
        return """
            {
              "tag_name": "%s",
              "name": "BuildTools Release",
              "assets": [
                {
                  "name": "BuildTools.jar",
                  "browser_download_url": "%s"%s
                }
              ]
            }
            """.formatted(tagName, downloadUrl, digestEntry);
    }

    private static final class HttpFixtureServer implements AutoCloseable
    {
        private final HttpServer httpServer;
        private final List<Headers> recordedHeaders = new ArrayList<>();

        private HttpFixtureServer()
            throws IOException
        {
            httpServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        }

        private static HttpFixtureServer json(int statusCode, String body)
            throws IOException
        {
            final HttpFixtureServer server = new HttpFixtureServer();
            server.addJson("/metadata", statusCode, body, Map.of());
            server.start();
            return server;
        }

        private void addJson(String path, int statusCode, String body, Map<String, String> responseHeaders)
        {
            httpServer.createContext(path, exchange ->
            {
                recordHeaders(exchange);
                final byte[] responseBytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                responseHeaders.forEach((key, value) -> exchange.getResponseHeaders().add(key, value));
                exchange.sendResponseHeaders(statusCode, responseBytes.length);
                exchange.getResponseBody().write(responseBytes);
                exchange.close();
            });
        }

        private void addRedirect(String path, int statusCode, String location)
        {
            httpServer.createContext(path, exchange ->
            {
                recordHeaders(exchange);
                exchange.getResponseHeaders().add("Location", location);
                exchange.sendResponseHeaders(statusCode, -1);
                exchange.close();
            });
        }

        private void start()
        {
            httpServer.start();
        }

        private URI uri(String path)
        {
            return URI.create("http://127.0.0.1:%d%s".formatted(httpServer.getAddress().getPort(), path));
        }

        private List<Headers> recordedHeaders()
        {
            return recordedHeaders;
        }

        private Headers singleRequestHeaders()
        {
            assertThat(recordedHeaders).hasSize(1);
            return recordedHeaders.getFirst();
        }

        private void recordHeaders(HttpExchange exchange)
        {
            final Headers snapshot = new Headers();
            snapshot.putAll(exchange.getRequestHeaders());
            recordedHeaders.add(snapshot);
        }

        @Override
        public void close()
        {
            httpServer.stop(0);
        }
    }
}
