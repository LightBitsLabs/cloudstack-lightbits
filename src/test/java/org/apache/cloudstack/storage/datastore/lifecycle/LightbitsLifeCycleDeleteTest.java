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
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.apache.cloudstack.engine.subsystem.api.storage.DataStore;
import org.apache.cloudstack.storage.datastore.client.LightbitsApiClient;
import org.apache.cloudstack.storage.datastore.util.LightbitsPoolConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.cloud.storage.VMTemplateStoragePoolVO;
import com.cloud.storage.dao.VMTemplatePoolDao;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

/**
 * Deleting a pool removes what the plugin made on the cluster for THAT pool only: its cached
 * template volumes and any volume or snapshot named exactly like one of its objects. A sibling
 * pool in the same project, an environment whose name merely starts the same, and objects the
 * plugin did not make are left alone; an unreachable cluster does not stop the delete.
 */
class LightbitsLifeCycleDeleteTest {
    private static final long POOL = 7L;
    private static final String P = "/api/v2/projects/default";
    private static final String U1 = "11111111-1111-1111-1111-111111111111";
    private static final String U2 = "22222222-2222-2222-2222-222222222222";
    private static final String U3 = "33333333-3333-3333-3333-333333333333";
    private static final String U4 = "44444444-4444-4444-4444-444444444444";
    private static final String U5 = "55555555-5555-5555-5555-555555555555";
    private static final String U6 = "66666666-6666-6666-6666-666666666666";
    private static final String CS = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";

    private WireMockServer wm;
    private LightbitsPrimaryDataStoreLifeCycle lc;
    private final List<VMTemplateStoragePoolVO> templateRefs = new ArrayList<>();
    private final List<Long> removedRefs = new ArrayList<>();

    @BeforeEach
    void setUp() {
        wm = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wm.start();
        lc = new LightbitsPrimaryDataStoreLifeCycle();
        lc.setClientFactory(cfg -> new LightbitsApiClient("http://localhost:" + wm.port(), cfg.getJwt(), cfg.getProject(),
                java.net.http.HttpClient.newHttpClient(), 1));
        lc.poolConfig = id -> LightbitsPoolConfig.fromUrl("lightbits://h/default?environment=cs1", "jwt");
        lc.templatePoolDao = (VMTemplatePoolDao) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {VMTemplatePoolDao.class},
                (proxy, m, args) -> {
                    switch (m.getName()) {
                        case "listByPoolId": return args[0].equals(POOL) ? new ArrayList<>(templateRefs) : List.of();
                        case "remove": removedRefs.add((Long) args[0]); return true;
                        default: throw new UnsupportedOperationException(m.getName());
                    }
                });
        wm.stubFor(delete(anyUrl()).willReturn(aResponse().withStatus(200).withBody("{}")));
    }

    @AfterEach
    void tearDown() {
        wm.stop();
    }

    private static DataStore store(long id) {
        return (DataStore) Proxy.newProxyInstance(LightbitsLifeCycleDeleteTest.class.getClassLoader(), new Class<?>[] {DataStore.class},
                (proxy, m, args) -> {
                    if ("getId".equals(m.getName())) {
                        return id;
                    }
                    throw new UnsupportedOperationException(m.getName());
                });
    }

    private static String obj(String uuid, String name) {
        return "{\"UUID\":\"" + uuid + "\",\"name\":\"" + name + "\",\"state\":\"Available\",\"size\":\"1073741824\","
                + "\"replicaCount\":3,\"projectName\":\"default\",\"ETag\":\"1\",\"acl\":{\"values\":[\"ALLOW_NONE\"]}}";
    }

    private List<String> deleted() {
        return wm.findAll(deleteRequestedFor(anyUrl())).stream().map(r -> r.getUrl()).collect(Collectors.toList());
    }

    @Test
    void onlyThisPoolsObjectsAndCachedTemplatesAreRemoved() {
        VMTemplateStoragePoolVO ref = new VMTemplateStoragePoolVO(POOL, 201L, null);
        ref.setInstallPath(U6);
        templateRefs.add(ref);
        templateRefs.add(new VMTemplateStoragePoolVO(POOL, 202L, null));   // never copied: no volume to remove
        wm.stubFor(get(urlPathEqualTo(P + "/volumes")).willReturn(aResponse().withStatus(200).withBody("{\"volumes\":["
                + obj(U1, "cs-cs1-p7-" + CS) + ","                // this pool's
                + obj(U2, "cs-cs1-p8-" + CS) + ","                // a sibling pool in the same project
                + obj(U3, "cs-cs1-p7-p7-" + CS) + ","             // environment "cs1-p7", pool 7
                + obj(U4, "cs-cs1-p7-not-a-uuid") + ","           // not a name the plugin makes
                + obj(U5, "customer-volume") + "]}")));
        wm.stubFor(get(urlPathEqualTo(P + "/snapshots")).willReturn(aResponse().withStatus(200).withBody("{\"snapshots\":["
                + obj(U2, "cs-cs1-p7-" + CS + "-src") + ","       // this pool's clone-source snapshot, left behind
                + obj(U3, "cs-cs1-p8-" + CS + "-src") + ","       // the sibling pool's
                + obj(U5, "cs-cs1-p7-" + CS.replace('a', 'f')) + "]}")));

        lc.cleanupClusterObjects(store(POOL));

        assertEquals(List.of(P + "/volumes/" + U6, P + "/snapshots/" + U2, P + "/snapshots/" + U5, P + "/volumes/" + U1), deleted(),
                "the cached template volume, then this pool's snapshots and volume, nothing else");
        assertEquals(2, removedRefs.size(), "both template records of the pool are dropped");
    }

    @Test
    void anUnreachableClusterDoesNotStopThePoolDelete() {
        wm.stubFor(get(urlPathEqualTo(P + "/volumes")).willReturn(aResponse().withStatus(503).withBody("down")));
        wm.stubFor(get(urlPathEqualTo(P + "/snapshots")).willReturn(aResponse().withStatus(503).withBody("down")));
        lc.cleanupClusterObjects(store(POOL));   // logs what is left; does not throw
        assertTrue(deleted().isEmpty());
    }

    @Test
    void aTokenReplacementThatFailsCleansUpWithTheStoredToken() {
        int[] loads = {0};
        lc.poolConfig = id -> {
            if (loads[0]++ == 0) {
                throw new IllegalArgumentException("the token file /etc/cloudstack/management/x.jwt cannot be read");
            }
            return LightbitsPoolConfig.fromUrl("lightbits://h/default?environment=cs1", "jwt");
        };
        wm.stubFor(get(urlPathEqualTo(P + "/volumes")).willReturn(aResponse().withStatus(200).withBody("{\"volumes\":["
                + obj(U1, "cs-cs1-p7-" + CS) + "]}")));
        wm.stubFor(get(urlPathEqualTo(P + "/snapshots")).willReturn(aResponse().withStatus(200).withBody("{\"snapshots\":[]}")));
        lc.cleanupClusterObjects(store(POOL));
        assertEquals(2, loads[0]);
        assertEquals(List.of(P + "/volumes/" + U1), deleted());
        wm.verify(deleteRequestedFor(urlEqualTo(P + "/volumes/" + U1)));
    }
}
