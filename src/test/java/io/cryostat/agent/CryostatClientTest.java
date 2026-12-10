/*
 * Copyright The Cryostat Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.cryostat.agent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.cryostat.agent.CryostatClient.DiscoveryPublication;
import io.cryostat.agent.WebServer.CredentialsSnapshot;
import io.cryostat.agent.harvest.Harvester;
import io.cryostat.agent.model.DiscoveryNode;
import io.cryostat.agent.model.PluginInfo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hc.client5.http.classic.HttpClient;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CryostatClientTest {

    @Mock Executor executor;
    @Mock HttpClient http;
    @Mock ClassicHttpResponse response;
    @Mock HttpEntity responseEntity;

    private final ObjectMapper mapper = new ObjectMapper();
    private CryostatClient client;
    private static final String INSTANCE_ID = "test-instance-123";
    private static final String JVM_ID = "test-jvm-456";
    private static final String APP_NAME = "test-app";
    private static final URI BASE_URI = URI.create("http://cryostat.example.com:8181");
    private static final String REALM = "test-realm";

    @BeforeEach
    void setup() {
        DiscoveryPublication discoveryPublication =
                new DiscoveryPublication("MERGE", Map.of("namespace", "test-namespace"));
        client =
                new CryostatClient(
                        executor,
                        mapper,
                        http,
                        INSTANCE_ID,
                        JVM_ID,
                        APP_NAME,
                        BASE_URI,
                        REALM,
                        discoveryPublication,
                        0L);

        lenient()
                .doAnswer(
                        invocation -> {
                            Runnable r = invocation.getArgument(0);
                            r.run();
                            return CompletableFuture.completedFuture(null);
                        })
                .when(executor)
                .execute(any(Runnable.class));
    }

    @Test
    void testRegisterPostsAgentRegistration() throws Exception {
        URI callback = URI.create("http://agent.example.com:9977");
        JsonNode requestBody =
                capturePostBody(
                        "{\"id\":\"plugin-id\",\"token\":\"token\",\"env\":[]}",
                        () -> {
                            PluginInfo pluginInfo =
                                    client.register(
                                                    callback,
                                                    new CredentialsSnapshot(
                                                            "testuser",
                                                            "testpass"
                                                                    .getBytes(
                                                                            StandardCharsets
                                                                                    .US_ASCII)),
                                                    List.of(discoveryNode(callback)))
                                            .get();
                            assertEquals("plugin-id", pluginInfo.getId());
                            assertEquals("token", pluginInfo.getToken());
                            return pluginInfo;
                        });

        ArgumentCaptor<HttpPost> requestCaptor = ArgumentCaptor.forClass(HttpPost.class);
        verify(http).execute(any(HttpHost.class), requestCaptor.capture());
        assertEquals(
                "/api/v5/discovery/plugins/agent", requestCaptor.getValue().getUri().getPath());

        assertEquals(REALM, requestBody.get("realm").asText());
        assertEquals(callback.toString(), requestBody.get("callback").asText());
        assertEquals("MERGE", requestBody.get("fillStrategy").asText());
        assertEquals("test-namespace", requestBody.get("context").get("namespace").asText());
        assertEquals("testuser", requestBody.get("credential").get("username").asText());
        assertEquals("testpass", requestBody.get("credential").get("password").asText());
        assertEquals("agent-node", requestBody.get("nodes").get(0).get("name").asText());
    }

    @Test
    void testRefreshRegistrationPostsOnlyExistingRegistrationIdentity() throws Exception {
        URI callback = URI.create("http://agent.example.com:9977");
        JsonNode requestBody =
                capturePostBody(
                        "{\"id\":\"plugin-id\",\"token\":\"new-token\",\"env\":[]}",
                        () -> {
                            PluginInfo refreshed =
                                    client.refreshRegistration(
                                                    callback,
                                                    new PluginInfo(
                                                            "plugin-id",
                                                            "current-token",
                                                            List.of()))
                                            .get();
                            assertEquals("plugin-id", refreshed.getId());
                            assertEquals("new-token", refreshed.getToken());
                            return refreshed;
                        });

        ArgumentCaptor<HttpPost> requestCaptor = ArgumentCaptor.forClass(HttpPost.class);
        verify(http).execute(any(HttpHost.class), requestCaptor.capture());
        assertEquals("/api/v5/discovery/plugins", requestCaptor.getValue().getUri().getPath());

        assertEquals("plugin-id", requestBody.get("id").asText());
        assertEquals("current-token", requestBody.get("token").asText());
        assertEquals(REALM, requestBody.get("realm").asText());
        assertEquals(callback.toString(), requestBody.get("callback").asText());
        assertEquals(4, requestBody.size());
        assertFalse(requestBody.has("credential"));
        assertFalse(requestBody.has("nodes"));
    }

    @Test
    void testActivateRegistrationRefreshPostsOnlyCallbackIdentity() throws Exception {
        URI callback = URI.create("http://agent.example.com:9977");
        JsonNode requestBody =
                capturePostBody(
                        "{\"id\":\"plugin-id\",\"token\":\"new-token\",\"env\":[]}",
                        () -> {
                            PluginInfo activated =
                                    client.activateRegistrationRefresh(callback).get();
                            assertEquals("plugin-id", activated.getId());
                            assertEquals("new-token", activated.getToken());
                            return activated;
                        });

        ArgumentCaptor<HttpPost> requestCaptor = ArgumentCaptor.forClass(HttpPost.class);
        verify(http).execute(any(HttpHost.class), requestCaptor.capture());
        assertEquals("/api/v5/discovery/plugins", requestCaptor.getValue().getUri().getPath());

        assertEquals(REALM, requestBody.get("realm").asText());
        assertEquals(callback.toString(), requestBody.get("callback").asText());
        assertEquals(2, requestBody.size());
        assertFalse(requestBody.has("id"));
        assertFalse(requestBody.has("token"));
        assertFalse(requestBody.has("credential"));
        assertFalse(requestBody.has("nodes"));
    }

    @Test
    void testRefreshRegistrationRejectsResponseWithoutPluginInfo() throws Exception {
        URI callback = URI.create("http://agent.example.com:9977");
        when(http.execute(any(HttpHost.class), any(HttpPost.class))).thenReturn(response);
        when(response.getCode()).thenReturn(204);
        when(response.getEntity()).thenReturn(null);

        ExecutionException exception =
                assertThrows(
                        ExecutionException.class,
                        () ->
                                client.refreshRegistration(
                                                callback,
                                                new PluginInfo(
                                                        "plugin-id", "current-token", List.of()))
                                        .get());

        RegistrationException registrationException =
                assertInstanceOf(RegistrationException.class, exception.getCause());
        IOException cause = assertInstanceOf(IOException.class, registrationException.getCause());
        assertEquals("Response (204) contained no plugin information", cause.getMessage());
    }

    @Test
    void testRegisterIncludesRealmInCredentialMatchExpression() throws Exception {
        URI callback = URI.create("http://agent.example.com:9977");
        JsonNode requestBody = captureRegistrationRequest(client, callback);

        String matchExpression = requestBody.get("credential").get("matchExpression").asText();
        assertTrue(matchExpression.contains("target.connectUrl"));
        assertTrue(matchExpression.contains(callback.toString()));
        assertTrue(matchExpression.contains("target.annotations.platform[\"INSTANCE_ID\"]"));
        assertTrue(matchExpression.contains(INSTANCE_ID));
        assertTrue(matchExpression.contains("target.annotations.cryostat[\"REALM\"]"));
        assertTrue(matchExpression.contains(REALM));
    }

    @Test
    void testRegisterUsesConfiguredRealmInCredentialMatchExpression() throws Exception {
        String differentRealm = "production-realm";
        DiscoveryPublication discoveryPublication = new DiscoveryPublication("MERGE", Map.of());
        CryostatClient clientWithDifferentRealm =
                new CryostatClient(
                        executor,
                        mapper,
                        http,
                        INSTANCE_ID,
                        JVM_ID,
                        APP_NAME,
                        BASE_URI,
                        differentRealm,
                        discoveryPublication,
                        0L);

        URI callback = URI.create("http://agent.example.com:9977");
        JsonNode requestBody = captureRegistrationRequest(clientWithDifferentRealm, callback);

        String matchExpression = requestBody.get("credential").get("matchExpression").asText();
        assertTrue(matchExpression.contains(differentRealm));
        assertFalse(matchExpression.contains(REALM));
    }

    @Test
    void testUploadExceedingTimeoutAbortsInFlightRequest() throws Exception {
        ExecutorService realExecutor = Executors.newSingleThreadExecutor();
        Path recording = Files.createTempFile("upload-timeout", ".jfr");
        Files.write(recording, new byte[] {'F', 'L', 'R', 0});
        try {
            CryostatClient timeoutClient =
                    new CryostatClient(
                            realExecutor,
                            mapper,
                            http,
                            INSTANCE_ID,
                            JVM_ID,
                            APP_NAME,
                            BASE_URI,
                            REALM,
                            new DiscoveryPublication("MERGE", Map.of()),
                            200L);
            AtomicBoolean abortedWhileInFlight = new AtomicBoolean();
            when(http.execute(any(HttpHost.class), any(HttpPost.class)))
                    .thenAnswer(
                            invocation -> {
                                HttpPost request = invocation.getArgument(1);
                                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                                while (!request.isCancelled() && System.nanoTime() < deadline) {
                                    Thread.sleep(25);
                                }
                                abortedWhileInFlight.set(request.isCancelled());
                                throw new IOException("request aborted");
                            });

            CompletableFuture<Void> upload =
                    timeoutClient.upload(
                            Harvester.PushType.SCHEDULED, Optional.empty(), 5, Map.of(), recording);

            ExecutionException ex =
                    assertThrows(ExecutionException.class, () -> upload.get(5, TimeUnit.SECONDS));
            assertInstanceOf(IOException.class, ex.getCause());
            assertTrue(abortedWhileInFlight.get(), "in-flight request should have been aborted");
        } finally {
            realExecutor.shutdownNow();
            Files.deleteIfExists(recording);
        }
    }

    @Test
    void testPushHeapDumpSuccessDeletesFile() throws Exception {
        Path heapDump = Files.createTempFile("test-heapdump", ".hprof");
        Files.write(heapDump, new byte[] {1, 2, 3, 4});
        when(http.execute(any(HttpHost.class), any(HttpPost.class))).thenReturn(response);
        when(response.getCode()).thenReturn(200);

        CompletableFuture<Void> future = client.pushHeapDump(heapDump, "req-123");
        future.get(5, TimeUnit.SECONDS);

        verify(http).execute(any(HttpHost.class), any(HttpPost.class));
        assertFalse(Files.exists(heapDump), "heap dump file should be deleted after upload");
    }

    @Test
    void testPushHeapDumpFailureDeletesFile() throws Exception {
        Path heapDump = Files.createTempFile("test-heapdump", ".hprof");
        Files.write(heapDump, new byte[] {1, 2, 3, 4});
        when(http.execute(any(HttpHost.class), any(HttpPost.class)))
                .thenThrow(new IOException("network error"));

        CompletableFuture<Void> future = client.pushHeapDump(heapDump, "req-123");
        ExecutionException ex =
                assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
        assertInstanceOf(IOException.class, ex.getCause());

        verify(http).execute(any(HttpHost.class), any(HttpPost.class));
        assertFalse(
                Files.exists(heapDump), "heap dump file should be deleted even if upload fails");
    }

    @Test
    void testUploadSuccess() throws Exception {
        Path recording = Files.createTempFile("test-recording", ".jfr");
        Files.write(recording, new byte[] {'F', 'L', 'R', 0});
        try {
            when(http.execute(any(HttpHost.class), any(HttpPost.class))).thenReturn(response);
            when(response.getCode()).thenReturn(200);

            CompletableFuture<Void> future =
                    client.upload(
                            Harvester.PushType.SCHEDULED, Optional.empty(), 5, Map.of(), recording);
            future.get(5, TimeUnit.SECONDS);

            verify(http).execute(any(HttpHost.class), any(HttpPost.class));
        } finally {
            Files.deleteIfExists(recording);
        }
    }

    private JsonNode captureRegistrationRequest(CryostatClient client, URI callback)
            throws Exception {
        return capturePostBody(
                "{\"id\":\"plugin-id\",\"token\":\"token\",\"env\":[]}",
                () ->
                        client.register(
                                        callback,
                                        new CredentialsSnapshot(
                                                "testuser",
                                                "testpass".getBytes(StandardCharsets.US_ASCII)),
                                        List.of(discoveryNode(callback)))
                                .get());
    }

    private JsonNode capturePostBody(String responseJson, Callable<?> operation) throws Exception {
        AtomicReference<String> submittedRequestBody = new AtomicReference<>();

        when(http.execute(any(HttpHost.class), any(HttpPost.class)))
                .thenAnswer(
                        invocation -> {
                            HttpPost request = invocation.getArgument(1);
                            ByteArrayOutputStream out = new ByteArrayOutputStream();
                            request.getEntity().writeTo(out);
                            submittedRequestBody.set(out.toString(StandardCharsets.UTF_8));
                            return response;
                        });
        when(response.getCode()).thenReturn(200);
        when(response.getEntity()).thenReturn(responseEntity);
        when(responseEntity.getContent()).thenReturn(new StringEntity(responseJson).getContent());

        operation.call();

        return mapper.readTree(submittedRequestBody.get());
    }

    private DiscoveryNode discoveryNode(URI callback) {
        return new DiscoveryNode(
                "agent-node",
                "CryostatAgent",
                new DiscoveryNode.Target(
                        REALM,
                        callback,
                        APP_NAME,
                        INSTANCE_ID,
                        JVM_ID,
                        1234,
                        "agent.example.com",
                        9977,
                        "io.cryostat.agent.Agent",
                        1_700_000_000L));
    }
}
