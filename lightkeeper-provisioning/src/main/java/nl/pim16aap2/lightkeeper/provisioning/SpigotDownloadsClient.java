package nl.pim16aap2.lightkeeper.provisioning;

import nl.pim16aap2.lightkeeper.nms.api.ServerCompatibility;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.lang.System.Logger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Resolves BuildTools release metadata for Spigot server preparation from the GitHub Releases REST API.
 * <p>
 * Metadata includes a stable build identity, the pinned {@code BuildTools.jar} asset download URI, and the optional
 * SHA-256 digest published by GitHub for checksum verification. When the {@code GITHUB_TOKEN} environment variable
 * (or fallback {@code GH_TOKEN} when {@code GITHUB_TOKEN} is unset or blank) is present and non-blank, it is sent as a
 * bearer token to the configured metadata origin to avoid unauthenticated GitHub API rate limits.
 */
public final class SpigotDownloadsClient
{
    private static final String BUILDTOOLS_BUILD_IDENTITY_PREFIX = "spigot-buildtools-build-";
    private static final String BUILDTOOLS_TAG_IDENTITY_PREFIX = "spigot-buildtools-tag-";
    private static final String BUILDTOOLS_ASSET_NAME = "BuildTools.jar";
    private static final String GITHUB_TOKEN_ENV_VAR = "GITHUB_TOKEN";
    private static final String GH_TOKEN_ENV_VAR = "GH_TOKEN";
    private static final String GITHUB_API_ACCEPT_HEADER = "application/vnd.github+json";
    private static final String GITHUB_API_VERSION = "2022-11-28";
    private static final String SHA256_DIGEST_PREFIX = "sha256:";
    private static final int MAX_REDIRECTS = 5;
    private static final URI DEFAULT_BUILDTOOLS_METADATA_URI = URI.create(
        "https://api.github.com/repos/SpigotMC/BuildTools/releases/latest"
    );
    private static final Pattern BUILDTOOLS_TAG_PATTERN =
        Pattern.compile("^build/b(?<buildNumber>\\d+)$");
    private static final Pattern SHA256_HEX_PATTERN =
        Pattern.compile("^[0-9a-fA-F]{64}$");

    private final Logger log;
    private final String userAgent;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final URI buildToolsMetadataUri;
    private final @Nullable String githubToken;

    /**
     * Creates a resolver for Spigot BuildTools metadata using the GitHub Releases REST API.
     * <p>
     * Reads the optional {@code GITHUB_TOKEN} environment variable, falling back to {@code GH_TOKEN} when
     * {@code GITHUB_TOKEN} is unset or blank. When a non-blank token is found, it is attached as a bearer token on
     * same-origin metadata requests.
     *
     * @param log
     *     Diagnostic log sink.
     * @param userAgent
     *     HTTP user-agent used for BuildTools metadata requests.
     */
    public SpigotDownloadsClient(Logger log, String userAgent)
    {
        this(
            log,
            userAgent,
            DEFAULT_BUILDTOOLS_METADATA_URI,
            resolveGitHubToken(System::getenv)
        );
    }

    /**
     * Creates a resolver for Spigot BuildTools metadata with explicit endpoint and authentication overrides.
     *
     * @param log
     *     Diagnostic log sink.
     * @param userAgent
     *     HTTP user-agent used for BuildTools metadata requests.
     * @param buildToolsMetadataUri
     *     GitHub Releases metadata URI for the currently active BuildTools release.
     * @param githubToken
     *     Optional GitHub bearer token; {@code null} or blank values are treated as absent.
     */
    SpigotDownloadsClient(
        Logger log,
        String userAgent,
        URI buildToolsMetadataUri,
        @Nullable String githubToken)
    {
        this.log = Objects.requireNonNull(log, "log may not be null.");
        this.userAgent = validateUserAgent(userAgent);
        this.buildToolsMetadataUri =
            Objects.requireNonNull(buildToolsMetadataUri, "buildToolsMetadataUri may not be null.");
        this.githubToken = normalizeOptionalToken(githubToken);
        this.httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(15))
            .build();
        this.objectMapper = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    }

    /**
     * Resolves the Spigot build metadata for a requested version from the latest BuildTools GitHub release.
     *
     * @param requestedVersion
     *     Requested Minecraft version, or {@code latest-supported}.
     * @return Resolved metadata for BuildTools, including its pinned asset download URI and optional SHA-256 digest.
     * @throws ProvisioningException
     *     When version resolution, GitHub Releases API lookup, or asset metadata parsing fails.
     */
    public SpigotBuildMetadata resolveBuild(String requestedVersion)
        throws ProvisioningException
    {
        final var selection = ServerVersionSelector.parse(ServerVersionSelector.Backend.SPIGOT, requestedVersion);
        final String resolvedVersion = selection.release().minecraftVersion();
        if (requestedVersion.trim().equalsIgnoreCase(ServerCompatibility.LATEST_SUPPORTED))
        {
            log.log(
                Logger.Level.INFO,
                "Resolved Spigot latest-supported version to Minecraft %s.".formatted(resolvedVersion)
            );
        }

        final JsonNode releaseMetadata = fetchBuildToolsMetadata();
        final String buildToolsIdentity = resolveBuildToolsIdentity(releaseMetadata);
        final JsonNode buildToolsAsset = findBuildToolsAsset(releaseMetadata);
        final URI buildToolsUri = requireDownloadUri(buildToolsAsset);
        final String buildToolsSha256 = resolveBuildToolsSha256(buildToolsAsset);

        return new SpigotBuildMetadata(
            resolvedVersion,
            buildToolsUri,
            buildToolsIdentity,
            buildToolsSha256
        );
    }

    private String resolveBuildToolsIdentity(JsonNode releaseMetadata)
        throws ProvisioningException
    {
        final JsonNode tagNameNode = releaseMetadata.path("tag_name");
        final String tagName = tagNameNode.isString() ? tagNameNode.asString().trim() : "";
        if (tagName.isEmpty())
        {
            throw new ProvisioningException(
                "Failed to resolve BuildTools release tag from metadata at '%s'."
                    .formatted(buildToolsMetadataUri)
            );
        }

        final var matcher = BUILDTOOLS_TAG_PATTERN.matcher(tagName);
        if (matcher.matches())
        {
            return BUILDTOOLS_BUILD_IDENTITY_PREFIX + matcher.group("buildNumber");
        }

        return BUILDTOOLS_TAG_IDENTITY_PREFIX + tagName;
    }

    private JsonNode findBuildToolsAsset(JsonNode releaseMetadata)
        throws ProvisioningException
    {
        final JsonNode assetsNode = releaseMetadata.path("assets");
        if (assetsNode.isArray())
        {
            for (final JsonNode assetNode : assetsNode)
            {
                final JsonNode nameNode = assetNode.path("name");
                if (nameNode.isString() && BUILDTOOLS_ASSET_NAME.equals(nameNode.asString()))
                {
                    return assetNode;
                }
            }
        }

        throw new ProvisioningException(
            "Failed to find '%s' asset in BuildTools release metadata at '%s'."
                .formatted(BUILDTOOLS_ASSET_NAME, buildToolsMetadataUri)
        );
    }

    private URI requireDownloadUri(JsonNode assetNode)
        throws ProvisioningException
    {
        final JsonNode urlNode = assetNode.path("browser_download_url");
        final String url = urlNode.isString() ? urlNode.asString().trim() : "";
        if (url.isEmpty())
        {
            throw new ProvisioningException(
                "BuildTools asset '%s' in release metadata at '%s' has no download URL."
                    .formatted(BUILDTOOLS_ASSET_NAME, buildToolsMetadataUri)
            );
        }

        final URI uri;
        try
        {
            uri = URI.create(url);
        }
        catch (IllegalArgumentException exception)
        {
            throw new ProvisioningException(
                "BuildTools asset '%s' in release metadata at '%s' has invalid download URL '%s'."
                    .formatted(BUILDTOOLS_ASSET_NAME, buildToolsMetadataUri, url),
                exception
            );
        }

        final String scheme = uri.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))
        {
            throw new ProvisioningException(
                "BuildTools asset '%s' in release metadata at '%s' download URL '%s' must use http or https."
                    .formatted(BUILDTOOLS_ASSET_NAME, buildToolsMetadataUri, url)
            );
        }

        if (uri.getHost() == null || uri.getHost().isBlank())
        {
            throw new ProvisioningException(
                "BuildTools asset '%s' in release metadata at '%s' download URL '%s' must include a host."
                    .formatted(BUILDTOOLS_ASSET_NAME, buildToolsMetadataUri, url)
            );
        }

        return uri;
    }

    private @Nullable String resolveBuildToolsSha256(JsonNode assetNode)
        throws ProvisioningException
    {
        final JsonNode digestNode = assetNode.path("digest");
        if (digestNode.isMissingNode() || digestNode.isNull())
        {
            return null;
        }

        if (!digestNode.isString())
        {
            throw new ProvisioningException(
                "BuildTools asset '%s' in release metadata at '%s' has a non-string digest value."
                    .formatted(BUILDTOOLS_ASSET_NAME, buildToolsMetadataUri)
            );
        }

        final String digest = digestNode.asString().trim();
        if (digest.isEmpty())
        {
            return null;
        }

        if (digest.length() >= SHA256_DIGEST_PREFIX.length() &&
            digest.regionMatches(true, 0, SHA256_DIGEST_PREFIX, 0, SHA256_DIGEST_PREFIX.length()))
        {
            final String hex = digest.substring(SHA256_DIGEST_PREFIX.length());
            if (!SHA256_HEX_PATTERN.matcher(hex).matches())
            {
                throw new ProvisioningException(
                    "BuildTools asset '%s' in release metadata at '%s' has invalid SHA-256 digest '%s'."
                        .formatted(BUILDTOOLS_ASSET_NAME, buildToolsMetadataUri, digest)
                );
            }

            return hex.toLowerCase(Locale.ROOT);
        }

        log.log(
            Logger.Level.WARNING,
            "Ignoring unsupported BuildTools digest format '%s' from '%s'."
                .formatted(digest, buildToolsMetadataUri)
        );
        return null;
    }

    private JsonNode fetchBuildToolsMetadata()
        throws ProvisioningException
    {
        URI currentUri = buildToolsMetadataUri;
        for (int redirectCount = 0; redirectCount <= MAX_REDIRECTS; ++redirectCount)
        {
            final HttpResponse<String> response = sendMetadataRequest(currentUri);
            if (isRedirectStatus(response.statusCode()))
            {
                if (redirectCount >= MAX_REDIRECTS)
                {
                    break;
                }

                currentUri = resolveRedirectUri(currentUri, response);
                continue;
            }

            validateMetadataResponseStatus(currentUri, response);
            return parseMetadataBody(currentUri, response.body());
        }

        throw new ProvisioningException(
            "BuildTools metadata request to '%s' exceeded maximum of %d redirects."
                .formatted(buildToolsMetadataUri, MAX_REDIRECTS)
        );
    }

    private HttpResponse<String> sendMetadataRequest(URI requestUri)
        throws ProvisioningException
    {
        final HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(requestUri)
            .header("User-Agent", userAgent)
            .header("Accept", GITHUB_API_ACCEPT_HEADER)
            .header("X-GitHub-Api-Version", GITHUB_API_VERSION)
            .timeout(Duration.ofSeconds(30))
            .GET();
        if (githubToken != null && isSameOrigin(buildToolsMetadataUri, requestUri))
        {
            requestBuilder.header("Authorization", "Bearer " + githubToken);
        }

        try
        {
            return httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
        }
        catch (InterruptedException exception)
        {
            Thread.currentThread().interrupt();
            throw new ProvisioningException(
                "Failed to query BuildTools metadata at '%s'.".formatted(requestUri),
                exception
            );
        }
        catch (IOException exception)
        {
            throw new ProvisioningException(
                "Failed to query BuildTools metadata at '%s'.".formatted(requestUri),
                exception
            );
        }
    }

    private void validateMetadataResponseStatus(URI requestUri, HttpResponse<String> response)
        throws ProvisioningException
    {
        final int statusCode = response.statusCode();
        if (statusCode >= 200 && statusCode < 300)
        {
            return;
        }

        if ((statusCode == 403 || statusCode == 429) && isRateLimitResponse(response))
        {
            throw new ProvisioningException(
                ("BuildTools metadata request to '%s' was rate limited by GitHub (status %d). " +
                    "Set the GITHUB_TOKEN (or GH_TOKEN) environment variable (for example " +
                    "GITHUB_TOKEN: ${{ github.token }} in GitHub Actions env:) to authenticate requests " +
                    "and raise the API rate limit.")
                    .formatted(requestUri, statusCode)
            );
        }

        throw new ProvisioningException(
            "BuildTools metadata request to '%s' failed with status %d."
                .formatted(requestUri, statusCode)
        );
    }

    private JsonNode parseMetadataBody(URI requestUri, String body)
        throws ProvisioningException
    {
        try
        {
            return objectMapper.readTree(body);
        }
        catch (JacksonException exception)
        {
            throw new ProvisioningException(
                "Failed to parse BuildTools metadata response from '%s'."
                    .formatted(requestUri),
                exception
            );
        }
    }

    private static URI resolveRedirectUri(URI currentUri, HttpResponse<String> response)
        throws ProvisioningException
    {
        final String location = response.headers().firstValue("Location").orElse("").trim();
        if (location.isEmpty())
        {
            throw new ProvisioningException(
                "BuildTools metadata redirect from '%s' returned status %d without a Location header."
                    .formatted(currentUri, response.statusCode())
            );
        }

        final URI redirectUri;
        try
        {
            redirectUri = currentUri.resolve(location);
        }
        catch (IllegalArgumentException exception)
        {
            throw new ProvisioningException(
                "BuildTools metadata redirect from '%s' returned invalid Location '%s'."
                    .formatted(currentUri, location),
                exception
            );
        }

        final String scheme = redirectUri.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))
        {
            throw new ProvisioningException(
                "BuildTools metadata redirect from '%s' to '%s' must use http or https."
                    .formatted(currentUri, redirectUri)
            );
        }

        if (redirectUri.getHost() == null || redirectUri.getHost().isBlank())
        {
            throw new ProvisioningException(
                "BuildTools metadata redirect from '%s' to '%s' must include a host."
                    .formatted(currentUri, redirectUri)
            );
        }

        return redirectUri;
    }

    private static boolean isRedirectStatus(int statusCode)
    {
        return statusCode == 301 ||
            statusCode == 302 ||
            statusCode == 303 ||
            statusCode == 307 ||
            statusCode == 308;
    }

    private static boolean isRateLimitResponse(HttpResponse<String> response)
    {
        if (response.statusCode() == 429)
        {
            return true;
        }

        final String remainingHeader = response.headers().firstValue("X-RateLimit-Remaining").orElse("");
        if ("0".equals(remainingHeader.trim()))
        {
            return true;
        }

        final String body = response.body();
        return body != null && body.toLowerCase(Locale.ROOT).contains("rate limit");
    }

    private static boolean isSameOrigin(URI expected, URI target)
    {
        final String expectedScheme = expected.getScheme();
        final String targetScheme = target.getScheme();
        final String expectedHost = expected.getHost();
        final String targetHost = target.getHost();
        if (expectedScheme == null || targetScheme == null || expectedHost == null || targetHost == null)
        {
            return false;
        }

        return expectedScheme.equalsIgnoreCase(targetScheme) &&
            expectedHost.equalsIgnoreCase(targetHost) &&
            effectivePort(expected) == effectivePort(target);
    }

    private static int effectivePort(URI uri)
    {
        if (uri.getPort() != -1)
        {
            return uri.getPort();
        }

        final String scheme = uri.getScheme();
        if ("https".equalsIgnoreCase(scheme))
        {
            return 443;
        }
        if ("http".equalsIgnoreCase(scheme))
        {
            return 80;
        }
        return -1;
    }

    static @Nullable String resolveGitHubToken(Function<String, @Nullable String> envLookup)
    {
        Objects.requireNonNull(envLookup, "envLookup may not be null.");

        final String primaryToken = normalizeOptionalToken(envLookup.apply(GITHUB_TOKEN_ENV_VAR));
        if (primaryToken != null)
        {
            return primaryToken;
        }

        return normalizeOptionalToken(envLookup.apply(GH_TOKEN_ENV_VAR));
    }

    private static @Nullable String normalizeOptionalToken(@Nullable String token)
    {
        if (token == null)
        {
            return null;
        }

        final String trimmed = token.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String validateUserAgent(String userAgent)
    {
        if (userAgent == null || userAgent.isBlank())
        {
            throw new IllegalArgumentException("A non-empty BuildTools User-Agent is required.");
        }
        return userAgent;
    }
}
