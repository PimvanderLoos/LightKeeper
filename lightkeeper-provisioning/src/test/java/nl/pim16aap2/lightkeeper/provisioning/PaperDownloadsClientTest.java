package nl.pim16aap2.lightkeeper.provisioning;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;


import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class PaperDownloadsClientTest
{
    @Test
    void resolveBuild_shouldResolveExplicitStableVersion()
        throws Exception
    {
        // setup
        final URI buildsUri = URI.create("https://fill.papermc.io/v3/projects/paper/versions/1.21.11/builds");
        final PaperDownloadsClient client = createClient(Map.of(
            buildsUri,
            """
                [
                  {
                    "id": 116,
                    "channel": "STABLE",
                    "downloads": {
                      "server:default": {
                        "name": "paper-1.21.11-116.jar",
                        "url": "https://fill.papermc.io/v1/objects/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/paper.jar",
                        "checksums": {
                          "sha256": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
                        }
                      }
                    }
                  }
                ]
                """
        ));

        // execute
        final PaperBuildMetadata result = client.resolveBuild("1.21.11");

        // verify
        assertThat(result.minecraftVersion()).isEqualTo("1.21.11");
        assertThat(result.buildId()).isEqualTo(116L);
        assertThat(result.sha256()).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
    }

    @ParameterizedTest
    @CsvSource({"26.3, 263", "26.3-255, 255"})
    void resolveBuild_shouldSelectLatestOrPinnedStableBuild(String selector, long expectedBuild)
        throws Exception
    {
        // setup
        final URI buildsUri = URI.create("https://fill.papermc.io/v3/projects/paper/versions/26.3/builds");
        final PaperDownloadsClient client = createClient(Map.of(
            buildsUri,
            """
                [
                  {
                    "id": 263,
                    "channel": "STABLE",
                    "downloads": {
                      "server:default": {
                        "url": "https://fill-data.papermc.io/v1/objects/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/paper.jar"
                      }
                    }
                  },
                  {
                    "id": 255,
                    "channel": "STABLE",
                    "downloads": {
                      "server:default": {
                        "url": "https://fill-data.papermc.io/v1/objects/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb/paper.jar"
                      }
                    }
                  }
                ]
                """
        ));

        // execute
        final PaperBuildMetadata result = client.resolveBuild(selector);

        // verify
        assertThat(result.minecraftVersion()).isEqualTo("26.3");
        assertThat(result.buildId()).isEqualTo(expectedBuild);
    }

    @Test
    void resolveBuild_shouldResolveLatestSupportedVersion()
        throws Exception
    {
        // setup
        final URI buildsLatestUri = URI.create("https://fill.papermc.io/v3/projects/paper/versions/1.21.11/builds");
        final PaperDownloadsClient client = createClient(Map.of(
            buildsLatestUri,
            """
                [
                  {
                    "id": 116,
                    "channel": "STABLE",
                    "downloads": {
                      "server:default": {
                        "name": "paper.jar",
                        "url": "https://fill.papermc.io/v1/objects/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb/paper.jar",
                        "checksums": {
                          "sha256": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
                        }
                      }
                    }
                  }
                ]
                """
        ));

        // execute
        final PaperBuildMetadata result = client.resolveBuild("latest-supported");

        // verify
        assertThat(result.minecraftVersion()).isEqualTo("1.21.11");
        assertThat(result.buildId()).isEqualTo(116L);
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenVersionIsUnsupported()
        throws Exception
    {
        // setup
        final PaperDownloadsClient client = createClient(Map.of());

        // execute + verify
        assertThatThrownBy(() -> client.resolveBuild("26.1.2"))
            .isInstanceOf(ProvisioningException.class)
            .hasMessageContaining("Unsupported Paper version")
            .hasMessageContaining("1.21.11");
    }

    @Test
    void resolveBuild_shouldDeriveChecksumFromDownloadUrlWhenChecksumsAreMissing()
        throws Exception
    {
        // setup
        final URI buildsUri = URI.create("https://fill.papermc.io/v3/projects/paper/versions/1.21.11/builds");
        final PaperDownloadsClient client = createClient(Map.of(
            buildsUri,
            """
                [
                  {
                    "id": 115,
                    "channel": "STABLE",
                    "downloads": {
                      "server:default": {
                        "name": "paper.jar",
                        "url": "https://fill.papermc.io/v1/objects/cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc/paper.jar"
                      }
                    }
                  }
                ]
                """
        ));

        // execute
        final PaperBuildMetadata result = client.resolveBuild("1.21.11");

        // verify
        assertThat(result.sha256()).isEqualTo("cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc");
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenBuildIsMissing()
        throws Exception
    {
        // setup
        final URI buildsUri = URI.create("https://fill.papermc.io/v3/projects/paper/versions/1.21.11/builds");
        final PaperDownloadsClient client = createClient(Map.of(
            buildsUri,
            """
                [
                  {
                    "id": 116,
                    "channel": "EXPERIMENTAL",
                    "downloads": {}
                  }
                ]
                """
        ));

        // execute + verify
        assertThatThrownBy(() -> client.resolveBuild("1.21.11-116"))
            .isInstanceOf(ProvisioningException.class)
            .hasMessageContaining("Could not find a stable Paper build matching '1.21.11-116'");
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenLatestSupportedCannotBeResolved()
        throws Exception
    {
        // setup
        final URI buildsUri = URI.create("https://fill.papermc.io/v3/projects/paper/versions/1.21.11/builds");
        final PaperDownloadsClient client = createClient(Map.of(
            buildsUri,
            """
                [
                  {
                    "id": 116,
                    "channel": "STABLE",
                    "downloads": {
                      "server:default": {
                        "name": "paper.jar",
                        "url": "https://example.com/nohash/paper.jar"
                      }
                    }
                  }
                ]
                """
        ));

        // execute + verify
        assertThatThrownBy(() -> client.resolveBuild("latest-supported"))
            .isInstanceOf(ProvisioningException.class)
            .hasMessageContaining("Unable to resolve SHA-256 checksum");
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenResponseStatusIsNotSuccessful()
        throws Exception
    {
        // setup
        final HttpClient httpClient = mock(HttpClient.class);
        final HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(500);
        when(response.body()).thenReturn("{\"message\":\"fail\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(response);
        final PaperDownloadsClient client = createClient(httpClient);

        // execute + verify
        assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
            .isInstanceOf(ProvisioningException.class)
            .hasMessageContaining("failed with status");
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenApiReturnsOkFalse()
        throws Exception
    {
        // setup
        final URI buildsUri = URI.create("https://fill.papermc.io/v3/projects/paper/versions/1.21.11/builds");
        final PaperDownloadsClient client = createClient(Map.of(
            buildsUri,
            "{\"ok\":false,\"message\":\"denied\"}"
        ));

        // execute + verify
        assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
            .isInstanceOf(ProvisioningException.class)
            .hasMessageContaining("denied");
    }

    @Test
    void resolveBuild_shouldThrowExceptionWhenJsonIsInvalid()
        throws Exception
    {
        // setup
        final URI buildsUri = URI.create("https://fill.papermc.io/v3/projects/paper/versions/1.21.11/builds");
        final PaperDownloadsClient client = createClient(Map.of(
            buildsUri,
            "{invalid-json"
        ));

        // execute + verify
        assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
            .isInstanceOf(ProvisioningException.class)
            .hasMessageContaining("Failed to parse Fill API response");
    }

    @Test
    void resolveBuild_shouldRestoreInterruptStatusWhenHttpClientIsInterrupted()
        throws Exception
    {
        // setup
        final HttpClient httpClient = mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
            .thenThrow(new InterruptedException("interrupted"));
        final PaperDownloadsClient client = createClient(httpClient);

        // execute + verify
        assertThatThrownBy(() -> client.resolveBuild("1.21.11"))
            .isInstanceOf(ProvisioningException.class)
            .hasMessageContaining("Failed to query Fill API");
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        Thread.interrupted();
    }

    @Test
    void constructor_shouldThrowExceptionWhenUserAgentIsBlank()
    {
        // execute + verify
        assertThatThrownBy(() -> new PaperDownloadsClient(System.getLogger("LightKeeper.Tests"), "  "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("User-Agent");
    }

    private static PaperDownloadsClient createClient(Map<URI, String> jsonByUri)
        throws Exception
    {
        final HttpClient httpClient = mock(HttpClient.class);
        for (Map.Entry<URI, String> entry : jsonByUri.entrySet())
        {
            final HttpResponse<String> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(200);
            when(response.body()).thenReturn(entry.getValue());
            when(httpClient.send(
                argThat(request -> request != null && request.uri().equals(entry.getKey())),
                any(HttpResponse.BodyHandler.class)
            )).thenReturn(response);
        }
        return createClient(httpClient);
    }

    @SuppressWarnings("unchecked")
    private static PaperDownloadsClient createClient(HttpClient httpClient)
    {
        final ObjectMapper objectMapper = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
        return new PaperDownloadsClient(System.getLogger("LightKeeper.Tests"), "LightKeeper/Tests", httpClient, objectMapper);
    }
}
