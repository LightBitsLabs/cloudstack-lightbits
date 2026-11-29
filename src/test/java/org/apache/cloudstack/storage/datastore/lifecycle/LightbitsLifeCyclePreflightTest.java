/*
 * Copyright 2026 Lightbits Labs Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.cloudstack.storage.datastore.lifecycle;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.cloudstack.storage.datastore.client.LightbitsApiClient;
import org.apache.cloudstack.storage.datastore.lifecycle.LightbitsPrimaryDataStoreLifeCycle.PreflightResult;
import org.apache.cloudstack.storage.datastore.util.LightbitsPoolConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

/**
 * Preflight runs entirely with a PROJECT-scoped JWT: access is proven via the
 * project-scoped volume list (not the cluster-wide GET /api/v2/cluster, which such a
 * token is denied), and capacity comes from GET /api/v2/nodes.
 */
class LightbitsLifeCyclePreflightTest {
    private WireMockServer wm;
    private LightbitsPrimaryDataStoreLifeCycle lc;

    @BeforeEach
    void setUp() {
        wm = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wm.start();
        lc = new LightbitsPrimaryDataStoreLifeCycle();
        // stub factory: talk to WireMock over plain HTTP instead of the cluster
        lc.setClientFactory(cfg -> new LightbitsApiClient(
                "http://localhost:" + wm.port(), cfg.getJwt(), cfg.getProject(),
                java.net.http.HttpClient.newHttpClient(), 1));
    }

    @AfterEach
    void tearDown() {
        wm.stop();
    }

    private static Map<String, Object> dsInfos(String url, String jwt) {
        Map<String, Object> m = new HashMap<>();
        m.put("url", url);
        Map<String, String> details = new HashMap<>();
        if (jwt != null) {
            details.put(LightbitsPoolConfig.KEY_JWT, jwt);
        }
        m.put("details", details);
        return m;
    }

    /** Stub the project-scoped access probe: volume list + project object. */
    private void stubProjectAccess() {
        wm.stubFor(get(urlPathEqualTo("/api/v2/projects/default/volumes")).atPriority(10)
                .willReturn(aResponse().withStatus(200).withBody("{\"volumes\":[]}")));
        wm.stubFor(get(urlPathEqualTo("/api/v2/projects/default/snapshots")).atPriority(10)
                .willReturn(aResponse().withStatus(200).withBody("{\"snapshots\":[]}")));
        wm.stubFor(get(urlEqualTo("/api/v2/projects/default"))
                .willReturn(aResponse().withStatus(200).withBody(
                    "{\"UUID\":\"12f11016-15cf-419a-887c-cefc791e52d3\",\"name\":\"default\"}")));
    }

    /** Stub the node list with the given per-node capacity statistics. */
    private void stubNodes(int nodeCount, long effectivePerNode, long freePerNode) {
        StringBuilder nodes = new StringBuilder("{\"nodes\":[");
        for (int i = 0; i < nodeCount; i++) {
            nodes.append(i == 0 ? "" : ",").append("{\"UUID\":\"n").append(i).append("\",\"state\":\"Active\",")
                 .append("\"statistics\":{\"effectivePhysicalStorage\":\"").append(effectivePerNode)
                 .append("\",\"freePhysicalStorage\":\"").append(freePerNode).append("\"}}");
        }
        nodes.append("]}");
        wm.stubFor(get(urlEqualTo("/api/v2/nodes")).willReturn(aResponse().withStatus(200).withBody(nodes.toString())));
    }

    @Test
    void preflightSucceedsWithProjectScopedToken() {
        stubProjectAccess();
        stubNodes(3, 30_000_000_000L, 20_000_000_000L);
        PreflightResult r = lc.preflight(dsInfos("lightbits://192.0.2.10/default?replicas=3&environment=cs1", "jwt-x"));
        assertEquals("default", r.config.getProject());
        // capacity = sum of effectivePhysicalStorage across nodes / replicas
        assertEquals(3 * 30_000_000_000L / 3, r.capacityBytes);
        assertFalse(r.detailsWithoutSecret.containsKey(LightbitsPoolConfig.KEY_JWT),
                "persisted details must not carry the JWT");
    }

    @Test
    void preflightSucceedsOnSingleNodeClusterWithOneReplica() {
        stubProjectAccess();
        stubNodes(1, 10_000_000_000L, 9_000_000_000L);
        PreflightResult r = lc.preflight(dsInfos("lightbits://h/default?replicas=1&environment=cs1", "jwt"));
        assertEquals(1, r.config.getReplicaCount());
        assertEquals(10_000_000_000L, r.capacityBytes);
    }

    @Test
    void preflightRejectsMoreReplicasThanNodes() {
        stubProjectAccess();
        stubNodes(1, 10_000_000_000L, 9_000_000_000L);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?replicas=3&environment=cs1", "jwt")));
        assertTrue(e.getMessage().contains("only 1 node"), e.getMessage());
        assertTrue(e.getMessage().contains("replicas=1"), e.getMessage());
    }

    @Test
    void preflightRejectsWhenNodeListUnavailable() {
        // The node list is the pool's capacity source; without it registration must fail
        // with an actionable error, never proceed on a fabricated capacity figure.
        stubProjectAccess();
        // /api/v2/nodes not stubbed -> 404
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?replicas=3&environment=cs1", "jwt")));
        assertTrue(e.getMessage().contains("node list"), e.getMessage());
    }

    @Test
    void preflightRejectsWhenNodesReportNoCapacity() {
        stubProjectAccess();
        stubNodes(3, 0L, 0L);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?replicas=3&environment=cs1", "jwt")));
        assertTrue(e.getMessage().contains("no effective physical capacity"), e.getMessage());
    }

    @Test
    void preflightRejectsWhenProjectAccessDenied() {
        // A token that cannot list the project's volumes (403) must fail registration
        // with a message pointing at the project-scoped JWT requirement.
        wm.stubFor(get(urlPathEqualTo("/api/v2/projects/default/volumes"))
                .willReturn(aResponse().withStatus(403).withBody("{\"message\":\"permission denied\"}")));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?environment=cs1", "jwt")));
        assertTrue(e.getMessage().contains("cannot access Lightbits project"), e.getMessage());
        assertTrue(e.getMessage().contains("refused the token"), e.getMessage());
        assertTrue(e.getMessage().contains("project-admin"), e.getMessage());
        assertFalse(e.getMessage().contains("no API endpoint answered"), e.getMessage());
    }

    @Test
    void preflightNamesTheNetworkWhenNoEndpointAnswers() throws Exception {
        int closed;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            closed = s.getLocalPort();
        }
        lc.setClientFactory(cfg -> new LightbitsApiClient(
                "http://localhost:" + closed, cfg.getJwt(), cfg.getProject(),
                java.net.http.HttpClient.newHttpClient(), 1));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?environment=cs1", "jwt")));
        assertTrue(e.getMessage().contains("no API endpoint answered"), e.getMessage());
        assertTrue(e.getMessage().contains("the token was not checked"), e.getMessage());
        assertFalse(e.getMessage().contains("refused the token"), e.getMessage());
        assertFalse(e.getMessage().contains("credentials"), e.getMessage());
    }

    @Test
    void aBrokenAnswerIsNotReportedAsAnUncheckedToken() {
        wm.stubFor(get(urlPathEqualTo("/api/v2/projects/default/volumes"))
                .willReturn(aResponse().withFault(com.github.tomakehurst.wiremock.http.Fault.CONNECTION_RESET_BY_PEER)));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?environment=cs1", "jwt")));
        assertTrue(e.getMessage().contains("no complete answer"), e.getMessage());
        assertFalse(e.getMessage().contains("the token was not checked"), e.getMessage());
    }

    @Test
    void anEndpointThatAnsweredIsNotHiddenByALaterRefusedConnection() throws Exception {
        int closed;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            closed = s.getLocalPort();
        }
        wm.stubFor(get(urlPathEqualTo("/api/v2/projects/default/volumes"))
                .willReturn(aResponse().withStatus(503).withBody("unavailable")));
        // the answering endpoint first, the refusing one last: the last failure is the refused connection
        lc.setClientFactory(cfg -> new LightbitsApiClient(
                List.of("http://localhost:" + wm.port(), "http://localhost:" + closed), cfg.getJwt(), cfg.getProject(),
                java.net.http.HttpClient.newHttpClient(), 1));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?environment=cs1", "jwt")));
        assertFalse(e.getMessage().contains("the token was not checked"), e.getMessage());
        assertTrue(e.getMessage().contains("an earlier attempt reached an endpoint"), e.getMessage());
    }

    @Test
    void preflightNamesTheProjectWhenTheClusterHasNone() {
        wm.stubFor(get(urlPathEqualTo("/api/v2/projects/default/volumes"))
                .willReturn(aResponse().withStatus(404).withBody("{\"message\":\"not found\"}")));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?environment=cs1", "jwt")));
        assertTrue(e.getMessage().contains("no such project"), e.getMessage());
        assertFalse(e.getMessage().contains("refused the token"), e.getMessage());
    }

    @Test
    void preflightNamesAClusterErrorAsSuch() {
        wm.stubFor(get(urlPathEqualTo("/api/v2/projects/default/volumes"))
                .willReturn(aResponse().withStatus(503).withBody("unavailable")));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?environment=cs1", "jwt")));
        assertTrue(e.getMessage().contains("answered with an error (HTTP 503)"), e.getMessage());
        assertFalse(e.getMessage().contains("refused the token"), e.getMessage());
    }

    @Test
    void preflightRejectsARefusedTokenWithoutPrintingIt() {
        wm.stubFor(get(urlPathEqualTo("/api/v2/projects/default/volumes"))
                .willReturn(aResponse().withStatus(401).withBody("denied")));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?environment=cs1", "bad-jwt")));
        assertTrue(e.getMessage().contains("cannot access Lightbits project"), e.getMessage());
        assertFalse(e.getMessage().contains("bad-jwt"), "credentials must not leak into errors");
    }

    @Test
    void preflightRejectsUnknownQosPolicy() {
        // A pool-default ?qosPolicy= that the project cannot see must fail registration,
        // not every subsequent volume create.
        stubProjectAccess();
        stubNodes(3, 30_000_000_000L, 20_000_000_000L);
        wm.stubFor(get(urlPathEqualTo("/api/v2/policies"))
                .willReturn(aResponse().withStatus(200).withBody("{\"policies\":[]}")));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?replicas=3&environment=cs1&qosPolicy=256rw", "jwt")));
        assertTrue(e.getMessage().contains("QoS policy '256rw'"), e.getMessage());
    }

    @Test
    void preflightRejectsWhenQosPolicyCheckFails() {
        // an unreadable policies route must surface as the same actionable error as the
        // other preflight checks, not as a raw API exception
        stubProjectAccess();
        stubNodes(3, 30_000_000_000L, 20_000_000_000L);
        wm.stubFor(get(urlPathEqualTo("/api/v2/policies"))
                .willReturn(aResponse().withStatus(403).withBody("{\"message\":\"permission denied\"}")));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?replicas=3&environment=cs1&qosPolicy=256rw", "jwt")));
        assertTrue(e.getMessage().contains("cannot verify Lightbits QoS policy"), e.getMessage());
    }

    @Test
    void preflightAcceptsKnownQosPolicy() {
        stubProjectAccess();
        stubNodes(3, 30_000_000_000L, 20_000_000_000L);
        wm.stubFor(get(urlPathEqualTo("/api/v2/policies"))
                .willReturn(aResponse().withStatus(200).withBody("{\"policies\":["
                    + "{\"UUID\":\"86d734f2-5557-48ee-abd7-3bdaf4841f11\",\"name\":\"256rw\",\"state\":\"Active\"}]}")));
        PreflightResult r = lc.preflight(
                dsInfos("lightbits://h/default?replicas=3&environment=cs1&qosPolicy=256rw", "jwt"));
        assertEquals("256rw", r.config.getQosPolicy());
    }

    @Test
    void preflightRejectsBadParamsBeforeAnyNetworkCall() {
        // no project in URL -> fails at parse, cluster never contacted
        assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h", "jwt")));
    }

    // ---- environment name already in use on the cluster ----

    private void stubVolumeNames(String... names) {
        StringBuilder b = new StringBuilder("{\"volumes\":[");
        for (int i = 0; i < names.length; i++) {
            b.append(i == 0 ? "" : ",").append("{\"UUID\":\"u").append(i).append("\",\"name\":\"").append(names[i])
             .append("\",\"state\":\"Available\",\"size\":\"1\",\"replicaCount\":1}");
        }
        wm.stubFor(get(urlPathEqualTo("/api/v2/projects/default/volumes")).atPriority(1)
                .willReturn(aResponse().withStatus(200).withBody(b.append("]}").toString())));
    }

    @Test
    void anEnvironmentNameUsedByAnotherCloudStackIsRefused() {
        stubProjectAccess();
        stubNodes(3, 30_000_000_000L, 20_000_000_000L);
        // pool 3 with environment cs1 exists on the cluster, but this CloudStack only has pool 1
        stubVolumeNames("cs-cs1-p3-11111111-2222-3333-4444-555555555555", "cs-cs1-p1-aaaaaaaa-2222-3333-4444-555555555555");
        lc.setKnownPoolIds(() -> java.util.Set.of(1L));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?replicas=3&environment=cs1", "jwt")));
        assertTrue(e.getMessage().contains("already in use"), e.getMessage());
        assertTrue(e.getMessage().contains("cs-cs1-p3-"), e.getMessage());
        assertTrue(e.getMessage().contains("[3]"), e.getMessage());
    }

    @Test
    void objectsOfOwnPoolsAndOfOtherEnvironmentsDoNotBlockRegistration() {
        stubProjectAccess();
        stubNodes(3, 30_000_000_000L, 20_000_000_000L);
        // a sibling pool of this CloudStack, another environment, a longer name with the same start, a foreign volume
        stubVolumeNames("cs-cs1-p1-aaaaaaaa-2222-3333-4444-555555555555", "cs-prod-p7-bbbbbbbb-2222-3333-4444-555555555555",
                "cs-cs1x-p9-cccccccc-2222-3333-4444-555555555555", "someone-elses-volume");
        lc.setKnownPoolIds(() -> java.util.Set.of(1L));
        lc.preflight(dsInfos("lightbits://h/default?replicas=3&environment=cs1", "jwt"));
    }

    @Test
    void anEnvironmentWhoseNameExtendsThisOneWithPDigitsIsNotMistakenForAPool() {
        stubProjectAccess();
        stubNodes(3, 30_000_000_000L, 20_000_000_000L);
        // pool 3 of environment "cs1-p7": for environment cs1 it is no pool 7 of its own
        stubVolumeNames("cs-cs1-p7-p3-eeeeeeee-2222-3333-4444-555555555555");
        lc.setKnownPoolIds(() -> java.util.Set.of(1L));
        lc.preflight(dsInfos("lightbits://h/default?replicas=3&environment=cs1", "jwt"));
    }

    @Test
    void aLeftoverSnapshotOfAnUnknownPoolBlocksRegistrationToo() {
        stubProjectAccess();
        stubNodes(3, 30_000_000_000L, 20_000_000_000L);
        wm.stubFor(get(urlPathEqualTo("/api/v2/projects/default/snapshots")).atPriority(1)
                .willReturn(aResponse().withStatus(200).withBody(
                    "{\"snapshots\":[{\"UUID\":\"s1\",\"name\":\"cs-cs1-p4-dddddddd-2222-3333-4444-555555555555-src\",\"state\":\"Available\"}]}")));
        lc.setKnownPoolIds(java.util.Set::of);
        assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?replicas=3&environment=cs1", "jwt")));
    }

    @Test
    void everyHostIsToldAboutThePoolRemovalAndAFailingHostDoesNotStopTheOthers() {
        java.util.List<Long> asked = new java.util.ArrayList<>();
        java.util.List<Long> unconfirmed = LightbitsPrimaryDataStoreLifeCycle.releaseHosts("pool", java.util.List.of(1L, 2L, 3L, 4L), hostId -> {
            asked.add(hostId);
            if (hostId == 2L) {
                return null;                                            // host down
            }
            if (hostId == 3L) {
                throw new com.cloud.utils.exception.CloudRuntimeException("agent busy");
            }
            return new com.cloud.agent.api.Answer(null, hostId != 4L, "refused");
        });
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(1L, 2L, 3L, 4L), asked);
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(2L, 3L, 4L), unconfirmed);
    }

    @Test
    void aRefusalWithNoDetailsIsStillCountedAsUnconfirmed() {
        java.util.List<Long> unconfirmed = LightbitsPrimaryDataStoreLifeCycle.releaseHosts("pool", java.util.List.of(1L, 2L),
                hostId -> new com.cloud.agent.api.Answer(null, hostId == 1L, null));
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(2L), unconfirmed);
    }

    @Test
    void cancellingMaintenanceBringsThePoolUpBeforeTheVmsAreRestarted() {
        java.util.List<String> calls = new java.util.ArrayList<>();
        lc.dataStoreHelper = new org.apache.cloudstack.storage.volume.datastore.PrimaryDataStoreHelper() {
            @Override
            public boolean cancelMaintain(org.apache.cloudstack.engine.subsystem.api.storage.DataStore store) {
                calls.add("pool up");
                return true;
            }
        };
        lc.storagePoolAutomation = (com.cloud.storage.StoragePoolAutomation) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {com.cloud.storage.StoragePoolAutomation.class}, (proxy, m, args) -> {
                    if (m.getName().equals("cancelMaintain")) {
                        calls.add("restart VMs");
                        throw new com.cloud.utils.exception.CloudRuntimeException("no capacity for a restart");
                    }
                    return m.getReturnType() == boolean.class ? Boolean.TRUE : null;
                });
        org.junit.jupiter.api.Assertions.assertThrows(com.cloud.utils.exception.CloudRuntimeException.class, () -> lc.cancelMaintain(null));
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of("pool up", "restart VMs"), calls);
    }

    @Test
    void inbandAuthNeedsTheClustersTrustedHostApi() {
        stubProjectAccess();
        stubNodes(3, 30_000_000_000L, 20_000_000_000L);
        wm.stubFor(get(urlEqualTo("/api/v2/projects/default/trustedHosts")).willReturn(aResponse().withStatus(501).withBody(
                "{\"code\":12,\"message\":\"In-Band authentication and its related APIs are disabled\"}")));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> lc.preflight(dsInfos("lightbits://h/default?replicas=3&environment=cs1&inbandAuth=true", "jwt")));
        assertTrue(e.getMessage().contains("InBandAuthentication feature flag"), e.getMessage());

        wm.stubFor(get(urlEqualTo("/api/v2/projects/default/trustedHosts")).willReturn(aResponse().withStatus(200)
                .withBody("{\"hosts\":[],\"nextOffset\":\"\"}")));
        assertTrue(lc.preflight(dsInfos("lightbits://h/default?replicas=3&environment=cs1&inbandAuth=true", "jwt")).config.isInbandAuth());
    }
}
