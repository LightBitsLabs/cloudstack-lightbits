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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.inject.Inject;

import org.apache.cloudstack.engine.subsystem.api.storage.ClusterScope;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStore;
import org.apache.cloudstack.engine.subsystem.api.storage.HostScope;
import org.apache.cloudstack.engine.subsystem.api.storage.PrimaryDataStoreLifeCycle;
import org.apache.cloudstack.engine.subsystem.api.storage.PrimaryDataStoreParameters;
import org.apache.cloudstack.engine.subsystem.api.storage.ZoneScope;
import org.apache.cloudstack.storage.datastore.client.LightbitsApiClient;
import org.apache.cloudstack.storage.datastore.client.LightbitsApiException;
import org.apache.cloudstack.storage.datastore.db.StoragePoolDetailsDao;
import org.apache.cloudstack.storage.datastore.util.LightbitsPoolConfig;
import org.apache.cloudstack.storage.datastore.util.LightbitsUtil;
import org.apache.cloudstack.storage.volume.datastore.PrimaryDataStoreHelper;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.cloud.agent.api.StoragePoolInfo;
import com.cloud.hypervisor.Hypervisor;
import com.cloud.hypervisor.Hypervisor.HypervisorType;
import com.cloud.storage.StoragePool;
import com.cloud.utils.crypt.DBEncryptionUtil;

public class LightbitsPrimaryDataStoreLifeCycle implements PrimaryDataStoreLifeCycle {

    private static final Logger LOG = LogManager.getLogger(LightbitsPrimaryDataStoreLifeCycle.class);

    @Inject
    PrimaryDataStoreHelper dataStoreHelper;
    @Inject
    com.cloud.storage.StoragePoolAutomation storagePoolAutomation;
    @Inject
    com.cloud.agent.AgentManager agentMgr;
    @Inject
    com.cloud.storage.dao.StoragePoolHostDao storagePoolHostDao;
    @Inject
    com.cloud.storage.StorageManager storageMgr;
    @Inject
    com.cloud.resource.ResourceManager resourceMgr;
    @Inject
    StoragePoolDetailsDao storagePoolDetailsDao;
    @Inject
    com.cloud.storage.dao.VMTemplatePoolDao templatePoolDao;
    @Inject
    org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao primaryDataStoreDao;

    /** Ids of the Lightbits pools this CloudStack knows; a seam for unit tests. */
    private java.util.function.Supplier<java.util.Set<Long>> knownPoolIds = () -> {
        java.util.Set<Long> ids = new java.util.HashSet<>();
        if (primaryDataStoreDao != null) {
            for (org.apache.cloudstack.storage.datastore.db.StoragePoolVO p
                    : primaryDataStoreDao.findPoolsByProvider(LightbitsUtil.PROVIDER_NAME)) {
                ids.add(p.getId());
            }
        }
        return ids;
    };

    public void setKnownPoolIds(java.util.function.Supplier<java.util.Set<Long>> supplier) {
        this.knownPoolIds = supplier;
    }

    /**
     * Refuse an environment name that is already in use in this project by someone else.
     *
     * Every object the plugin creates is named {@code cs-<environment>-p<poolId>-...}, and
     * deleting a pool removes every object with that pool's prefix. Pool ids are small numbers
     * that every CloudStack hands out from 1, so two deployments registering the same project
     * with the same environment name will sooner or later own the same prefix, and one's pool
     * delete destroys the other's volumes. Objects of a pool id this CloudStack does not have
     * are the evidence that the name is taken (or that a removed pool left objects behind,
     * which a new pool reaching that id would then adopt and delete).
     */
    void refuseEnvironmentInUseElsewhere(LightbitsPoolConfig cfg, LightbitsApiClient client) {
        java.util.regex.Pattern owned = java.util.regex.Pattern.compile(
                "^" + java.util.regex.Pattern.quote("cs-" + cfg.getEnvironment() + "-p") + "([0-9]+)-"
                        // the CloudStack uuid of the object, and "-src" on the snapshot behind a clone; anything
                        // else is another environment whose name starts with this one plus "-p<digits>-"
                        + LightbitsUtil.OBJECT_SUFFIX_REGEX);
        java.util.List<String> names = new java.util.ArrayList<>();
        try {
            client.listVolumes().forEach(v -> names.add(v.getName()));
            client.listSnapshots().forEach(s -> names.add(s.getName()));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("cannot list the objects of Lightbits project '" + cfg.getProject()
                    + "' to check that the environment name '" + cfg.getEnvironment() + "' is free: " + e.getMessage());
        }
        java.util.Set<Long> known = knownPoolIds.get();
        java.util.Map<Long, String> foreign = new java.util.TreeMap<>();
        for (String name : names) {
            java.util.regex.Matcher m = name == null ? null : owned.matcher(name);
            if (m != null && m.matches()) {
                long id = Long.parseLong(m.group(1));
                if (!known.contains(id)) {
                    foreign.putIfAbsent(id, name);
                }
            }
        }
        if (!foreign.isEmpty()) {
            throw new IllegalArgumentException("the environment name '" + cfg.getEnvironment() + "' is already in use in"
                    + " Lightbits project '" + cfg.getProject() + "': the cluster holds objects of pool id(s) "
                    + foreign.keySet() + " (for example " + foreign.values().iterator().next() + ") that are not pools of"
                    + " this CloudStack. Either another CloudStack deployment uses the same environment name, or a pool"
                    + " removed from this one left objects behind. Deleting a pool removes every object with its"
                    + " prefix, so a shared name can destroy the other deployment's volumes. Use another"
                    + " ?environment= name, or remove those objects from the cluster first.");
        }
    }

    /**
     * Parse + validate pool params and preflight the cluster (auth, project access,
     * capacity) BEFORE any pool row is created — a bad endpoint/JWT fails fast here
     * rather than leaving a half-registered pool. The credential is a PROJECT-scoped
     * JWT by design (never the cluster-wide system JWT), so every check here uses
     * routes such a token is allowed. Returns the details map (JWT excluded; the
     * caller encrypts it into storage_pool_details separately) and node-derived
     * capacity via {@link PreflightResult}.
     *
     * Multiple Lightbits pools may share one project (e.g. different replica factors or
     * compression settings): each pool's volumes are namespaced by the CloudStack pool id
     * (see LightbitsUtil.poolPrefix), so pools never collide and pool deletion only ever
     * removes that pool's own volumes.
     *
     * Note: the actual DataStore creation goes through PrimaryDataStoreHelper, which
     * needs the Spring-wired managed context, so it is exercised by the live/Marvin
     * tests rather than unit tests. This method isolates the unit-testable logic.
     */
    /**
     * The registration error, worded by cause: a cluster that did not answer points the operator at the
     * network, a refused token at the token, a missing project at the project name.
     */
    static String projectAccessError(LightbitsPoolConfig cfg, RuntimeException e) {
        String head = "cannot access Lightbits project '" + cfg.getProject() + "' at " + cfg.apiEndpoint() + ": ";
        if (!(e instanceof LightbitsApiException)) {
            return head + e.getMessage();
        }
        LightbitsApiException api = (LightbitsApiException) e;
        switch (api.getKind()) {
            case AUTH:
                return head + "the cluster refused the token (HTTP " + api.getHttpStatus() + "): " + e.getMessage()
                        + ": check the JWT is a project-admin token for this project";
            case NOT_FOUND:
                return head + "the cluster has no such project (HTTP 404): " + e.getMessage()
                        + ": check the project name in the URL";
            case TRANSIENT:
                if (api.isNeverSent()) {
                    return head + "no API endpoint answered: " + e.getMessage()
                            + ": check the addresses and port in the URL, that they are reachable from the management"
                            + " server, and the TLS fingerprint; the token was not checked";
                }
                if (api.getHttpStatus() < 0) {
                    return head + "no complete answer from the API (a request reached an endpoint, but the connection"
                            + " broke, timed out or the cluster answered with an error): " + e.getMessage() + ": check the"
                            + " network to the cluster and the cluster's health, and try again";
                }
                return head + "the cluster answered with an error (HTTP " + api.getHttpStatus() + "): " + e.getMessage()
                        + ": check the cluster's health and try again";
            default:
                return head + e.getMessage();
        }
    }

    public PreflightResult preflight(Map<String, Object> dsInfos) {
        String url = (String) dsInfos.get("url");
        @SuppressWarnings("unchecked")
        Map<String, String> details = (Map<String, String>) dsInfos.get("details");
        String jwt = org.apache.cloudstack.storage.datastore.util.LightbitsPoolSecret.tokenFromInput(details);

        LightbitsPoolConfig cfg = LightbitsPoolConfig.fromUrl(url, jwt);

        LightbitsApiClient client = clientFactory.create(cfg);

        // Project-scoped reachability + authorization check. The pool credential is a
        // PROJECT-scoped JWT (project-admin on cfg.getProject()); it is denied the
        // cluster-wide GET /api/v2/cluster (HTTP 403). verifyProjectAccess() instead lists
        // the project's volumes and reads the project object — calls this token is allowed —
        // proving in one step: endpoint reachable, credential valid, project exists/accessible.
        try {
            String projectUuid = client.verifyProjectAccess();
            LOG.info("Lightbits: verified access to project '{}'{}", cfg.getProject(),
                    projectUuid == null ? "" : " (uuid=" + projectUuid + ")");
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(projectAccessError(cfg, e));
        }

        refuseEnvironmentInUseElsewhere(cfg, client);

        // If a pool-default QoS policy is configured (?qosPolicy=<name>), verify it exists for
        // this project now, so a typo fails registration instead of every volume create.
        // Per-offering overrides (lightbitsQosPolicy) are NOT validated anywhere yet — an
        // unknown name there surfaces as the cluster's error at volume create.
        String qosName = cfg.getQosPolicy();
        if (qosName != null && !qosName.isBlank()) {
            boolean qosExists;
            try {
                qosExists = client.qosPolicyExists(qosName);
            } catch (RuntimeException e) {
                // keep the registration error story consistent: an unreadable policies route
                // surfaces as the same actionable IllegalArgumentException as the other checks
                throw new IllegalArgumentException("cannot verify Lightbits QoS policy '" + qosName
                        + "' for project '" + cfg.getProject() + "' at " + cfg.apiEndpoint() + ": "
                        + e.getMessage() + ": check the token can read GET /api/v2/policies,"
                        + " or remove ?qosPolicy= from the pool URL");
            }
            if (!qosExists) {
                throw new IllegalArgumentException("Lightbits QoS policy '" + qosName + "' (from ?qosPolicy=) "
                        + "was not found or is not visible to project '" + cfg.getProject() + "'. "
                        + "Create the policy, or make it Global or scoped to include this project, "
                        + "or remove ?qosPolicy= from the pool URL.");
            }
            LOG.info("Lightbits: pool default QoS policy '{}' validated for project '{}'", qosName, cfg.getProject());
        }

        // inbandAuth registers every host as a trusted host of the project; the cluster refuses
        // the trusted-host routes until its InBandAuthentication feature flag is on, so check
        // now rather than warn at every host connect.
        if (cfg.isInbandAuth()) {
            try {
                client.listTrustedHosts();
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("inbandAuth=true needs the cluster's trusted-host API, which project '"
                        + cfg.getProject() + "' cannot use at " + cfg.apiEndpoint() + ": " + e.getMessage()
                        + ": a cluster admin must turn on the InBandAuthentication feature flag first"
                        + " (lbcli enable feature-flag in-band-authentication)");
            }
        }

        // Node list (GET /api/v2/nodes) is readable by a project-scoped token and is this
        // pool's capacity source — the initial capacity here and every runtime stats cycle
        // (driver getStorageStats). It also feeds the replica-vs-node check. If it cannot be
        // read, registration fails with an actionable error rather than seeding a made-up
        // figure that CloudStack would allocate against.
        LightbitsApiClient.NodeCapacity nc;
        try {
            nc = client.nodeCapacity();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("cannot read the Lightbits node list (GET /api/v2/nodes) at "
                    + cfg.apiEndpoint() + ": " + e.getMessage()
                    + ": the node list supplies the pool's capacity and the replica-count check and is"
                    + " readable by a project-scoped JWT; check connectivity and the token's permissions");
        }

        // A volume cannot have more replicas than there are nodes.
        if (nc.nodeCount > 0 && cfg.getReplicaCount() > nc.nodeCount) {
            throw new IllegalArgumentException("replicas=" + cfg.getReplicaCount() + " but the Lightbits cluster"
                    + " has only " + nc.nodeCount + " node" + (nc.nodeCount == 1 ? "" : "s")
                    + "; set replicas=1.." + nc.nodeCount + " in the pool URL (single-node clusters use replicas=1)");
        }

        // Initial capacity = raw effective physical across nodes / replica count (logical bytes
        // this pool can provision). Refreshed at runtime via the driver's getStorageStats, which
        // reads the same node list. Refuse to register against a cluster reporting no capacity —
        // a fabricated figure would be worse than a pointed error.
        if (nc.effectivePhysicalBytes <= 0) {
            throw new IllegalArgumentException("the Lightbits nodes at " + cfg.apiEndpoint()
                    + " report no effective physical capacity; refusing to register the pool"
                    + " (is the cluster fully installed and its nodes Active?)");
        }
        long capacity = cfg.getReplicaCount() > 0
                ? nc.effectivePhysicalBytes / cfg.getReplicaCount()
                : nc.effectivePhysicalBytes;
        LOG.info("Lightbits: initial capacity for project '{}' = {} bytes ({} nodes, replicas={});"
                + " refreshed each stats cycle from GET /api/v2/nodes",
                cfg.getProject(), capacity, nc.nodeCount, cfg.getReplicaCount());

        Map<String, String> persisted = new HashMap<>(cfg.toDetailsWithoutSecret());
        return new PreflightResult(cfg, persisted, capacity);
    }

    /** Result of {@link #preflight}: validated config, details to persist, capacity from the cluster. */
    public static class PreflightResult {
        public final LightbitsPoolConfig config;
        public final Map<String, String> detailsWithoutSecret;
        public final long capacityBytes;

        public PreflightResult(LightbitsPoolConfig config, Map<String, String> detailsWithoutSecret, long capacityBytes) {
            this.config = config;
            this.detailsWithoutSecret = detailsWithoutSecret;
            this.capacityBytes = capacityBytes;
        }
    }

    /** Seam so preflight() is unit-testable with a mock client. */
    public interface ClientFactory {
        LightbitsApiClient create(LightbitsPoolConfig cfg);
    }

    private ClientFactory clientFactory = LightbitsPoolConfig::newClient;

    /** The stored configuration of a pool (tests: without the database and its encryption). */
    java.util.function.LongFunction<LightbitsPoolConfig> poolConfig =
            id -> org.apache.cloudstack.storage.datastore.util.LightbitsPoolSecret.load(storagePoolDetailsDao, id);

    public void setClientFactory(ClientFactory factory) {
        this.clientFactory = factory;
    }

    @Override
    public DataStore initialize(Map<String, Object> dsInfos) {
        PreflightResult pf = preflight(dsInfos);

        String name = (String) dsInfos.get("name");
        Long zoneId = (Long) dsInfos.get("zoneId");
        Long podId = (Long) dsInfos.get("podId");
        Long clusterId = (Long) dsInfos.get("clusterId");

        // Persist config as pool details; the JWT is encrypted at rest (never stored cleartext)
        // and chunked because it exceeds the varchar(255) detail-value column.
        Map<String, String> details = new HashMap<>(pf.detailsWithoutSecret);
        LightbitsPoolConfig.putChunked(details, LightbitsPoolConfig.KEY_JWT, DBEncryptionUtil.encrypt(pf.config.getJwt()));

        PrimaryDataStoreParameters params = new PrimaryDataStoreParameters();
        params.setType(LightbitsUtil.POOL_TYPE);   // v1: IscsiLUN (see LightbitsUtil / decision log Q3)
        params.setUuid(UUID.randomUUID().toString());
        // host/port/path back the required storage_pool columns (host_address, path);
        // the API endpoint identifies the cluster, project is the path segment.
        params.setHost(pf.config.getApiHost());
        params.setPort(pf.config.getApiPort());
        params.setPath("/" + pf.config.getProject());
        params.setName(name);
        params.setProviderName((String) dsInfos.get("providerName"));
        params.setManaged(true);
        params.setCapacityBytes(pf.capacityBytes);
        params.setUsedBytes(0);
        params.setHypervisorType(HypervisorType.KVM);
        params.setZoneId(zoneId);
        params.setPodId(podId);
        params.setClusterId(clusterId);
        params.setDetails(details);
        params.setTags((String) dsInfos.get("tags"));

        return dataStoreHelper.createPrimaryDataStore(params);
    }

    // Connect each eligible KVM host to the pool: this sends ModifyStoragePoolCommand,
    // which registers the pool with the host's LightbitsStorageAdaptor so per-volume
    // connectPhysicalDisk can resolve it at attach time. (No pool-wide mount; managed,
    // per-volume NVMe/TCP.)

    @Override
    public boolean attachCluster(DataStore store, ClusterScope scope) {
        org.apache.cloudstack.engine.subsystem.api.storage.PrimaryDataStoreInfo primary =
                (org.apache.cloudstack.engine.subsystem.api.storage.PrimaryDataStoreInfo) store;
        for (com.cloud.host.HostVO host :
                resourceMgr.getEligibleUpAndEnabledHostsInClusterForStorageConnection(primary)) {
            try {
                storageMgr.connectHostToSharedPool(host, store.getId());
            } catch (Exception e) {
                // tolerate per-host failure; the host reconnects the pool when it comes up
            }
        }
        dataStoreHelper.attachCluster(store);
        return true;
    }

    @Override
    public boolean attachHost(DataStore store, HostScope scope, StoragePoolInfo existingInfo) {
        return true;
    }

    @Override
    public boolean attachZone(DataStore dataStore, ZoneScope scope, HypervisorType hypervisorType) {
        for (com.cloud.host.HostVO host :
                resourceMgr.getEligibleUpAndEnabledHostsInZoneForStorageConnection(dataStore, scope.getScopeId(), hypervisorType)) {
            try {
                storageMgr.connectHostToSharedPool(host, dataStore.getId());
            } catch (Exception e) {
                // tolerate per-host failure
            }
        }
        dataStoreHelper.attachZone(dataStore, hypervisorType);
        return true;
    }

    // Maintenance follows CloudStack's standard flow (StoragePoolAutomation), as the in-tree
    // plugins do: the hosts are told to drop the pool (ModifyStoragePoolCommand add=false, which
    // is what lets a host disconnect from the cluster when its last Lightbits pool leaves), the
    // VMs with volumes on the pool are stopped, and cancelling maintenance registers the pool
    // on the hosts again and restarts those VMs.

    @Override
    public boolean maintain(DataStore store) {
        if (storagePoolAutomation != null) {
            storagePoolAutomation.maintain(store);
        }
        return dataStoreHelper.maintain(store);
    }

    @Override
    public boolean cancelMaintain(DataStore store) {
        // The pool goes Up first, as in CloudStack's in-tree plugins: the VM restarts that
        // cancelMaintain triggers must be able to place volumes on this pool, and a failed
        // restart must not leave the pool in maintenance.
        boolean up = dataStoreHelper.cancelMaintain(store);
        if (storagePoolAutomation != null) {
            storagePoolAutomation.cancelMaintain(store);
        }
        return up;
    }

    @Override
    public boolean deleteDataStore(DataStore store) {
        cleanupClusterObjects(store);
        if (agentMgr != null && storagePoolHostDao != null && store instanceof StoragePool) {
            List<Long> hostIds = new ArrayList<>();
            for (com.cloud.storage.StoragePoolHostVO ref : storagePoolHostDao.listByPoolId(store.getId())) {
                hostIds.add(ref.getHostId());
            }
            StoragePool pool = (StoragePool) store;
            releaseHosts(pool.getName(), hostIds, hostId -> agentMgr.easySend(hostId, new com.cloud.agent.api.DeleteStoragePoolCommand(pool)));
        }
        return dataStoreHelper.deletePrimaryDataStore(store);
    }

    /**
     * Tell every host of a pool that is being deleted to forget it, so the host can drop the
     * NVMe/TCP connections it no longer needs. Best effort: a host that is down or refuses
     * keeps its connections until it reboots, and that must not block deleting the pool.
     * Returns the hosts that did not confirm.
     */
    static List<Long> releaseHosts(String poolName, List<Long> hostIds, java.util.function.Function<Long, com.cloud.agent.api.Answer> send) {
        List<Long> unconfirmed = new ArrayList<>();
        for (Long hostId : hostIds) {
            String why = null;
            try {
                com.cloud.agent.api.Answer answer = send.apply(hostId);
                if (answer == null) {
                    why = "no answer (host down or disconnected)";
                } else if (!answer.getResult()) {
                    String details = answer.getDetails();
                    why = details == null || details.isBlank() ? "refused, no details given" : details;
                }
            } catch (RuntimeException e) {
                why = e.toString();
            }
            if (why != null) {
                unconfirmed.add(hostId);
                LOG.warn("Lightbits: host {} did not confirm the removal of pool {} ({}); its NVMe/TCP connections to the"
                        + " cluster stay until 'nvme disconnect' is run there or the host reboots", hostId, poolName, why);
            }
        }
        return unconfirmed;
    }

    /**
     * Remove everything the plugin created on the Lightbits cluster for THIS pool before the
     * pool row goes away: cached template volumes (template_spool_ref) and any leftover
     * volumes/snapshots (e.g. clone-source snapshots whose deletion was deferred because the
     * clone still existed). Guest volumes are already gone — CloudStack refuses to delete a
     * pool that still has volumes.
     *
     * The sweep is scoped to this pool's project AND its per-pool name prefix
     * {@code cs-<environment>-p<poolId>-} (see LightbitsUtil.poolPrefix). Because the prefix
     * contains this pool's numeric id, it can only ever match volumes THIS pool created —
     * so sibling pools sharing the same project and environment (e.g. a 2x-replica pool and
     * a 3x-replica pool) are never touched.
     *
     * Best-effort by design: an unreachable cluster must not wedge pool removal. Failures are
     * logged with the objects left behind.
     */
    void cleanupClusterObjects(DataStore store) {
        try {
            LightbitsPoolConfig cfg;
            try {
                cfg = poolConfig.apply(store.getId());
            } catch (IllegalArgumentException e) {
                // A failed token replacement (missing file, a token passed through the API) clears the
                // pending replacement and keeps the stored token: report it and clean up with that one.
                LOG.warn("Lightbits pool {} delete: {}; cleaning up with the stored token", store.getId(), e.getMessage());
                cfg = poolConfig.apply(store.getId());
            }
            LightbitsApiClient client = clientFactory.create(cfg);

            for (com.cloud.storage.VMTemplateStoragePoolVO ref : templatePoolDao.listByPoolId(store.getId())) {
                if (ref.getInstallPath() != null && !ref.getInstallPath().isBlank()) {
                    try {
                        client.deleteVolume(ref.getInstallPath());
                        LOG.info("Lightbits pool {} delete: removed cached template volume {}", store.getId(), ref.getInstallPath());
                    } catch (RuntimeException e) {
                        // one template must not stop the rest of the clean-up; the sweep by name below tries it again
                        LOG.warn("Lightbits pool {} delete: could not remove cached template volume {} ({})", store.getId(),
                                ref.getInstallPath(), e.getMessage());
                    }
                }
                templatePoolDao.remove(ref.getId());
            }

            // Only names that are exactly this pool's (prefix cs-<environment>-p<poolId>- plus a
            // CloudStack uuid): a prefix match would also take the objects of an environment
            // named "<environment>-p<poolId>" sharing the project.
            // A snapshot that still has a clone is refused by the cluster: it is kept for a second try
            // once the volumes are gone, and neither a refused snapshot nor a failed volume stops the sweep.
            java.util.List<org.apache.cloudstack.storage.datastore.client.model.Snapshot> refused = new java.util.ArrayList<>();
            for (org.apache.cloudstack.storage.datastore.client.model.Snapshot s : client.listSnapshots()) {
                if (LightbitsUtil.isPoolObject(cfg.getEnvironment(), store.getId(), s.getName())) {
                    try {
                        client.deleteSnapshot(s.getUuid());
                        LOG.info("Lightbits pool {} delete: swept snapshot {}", store.getId(), s.getName());
                    } catch (RuntimeException e) {
                        refused.add(s);
                    }
                }
            }
            for (org.apache.cloudstack.storage.datastore.client.model.Volume v : client.listVolumes()) {
                if (LightbitsUtil.isPoolObject(cfg.getEnvironment(), store.getId(), v.getName())) {
                    try {
                        client.deleteVolume(v.getUuid());
                        if (!refused.isEmpty()) {
                            client.waitForVolumeGone(v.getUuid());
                        }
                        LOG.info("Lightbits pool {} delete: swept volume {}", store.getId(), v.getName());
                    } catch (RuntimeException e) {
                        LOG.warn("Lightbits pool {} delete: could not remove volume {} ({}); remove it by hand",
                                store.getId(), v.getName(), e.getMessage());
                    }
                }
            }
            for (org.apache.cloudstack.storage.datastore.client.model.Snapshot s : refused) {
                try {
                    client.deleteSnapshot(s.getUuid());
                    LOG.info("Lightbits pool {} delete: swept snapshot {}", store.getId(), s.getName());
                } catch (RuntimeException e) {
                    LOG.warn("Lightbits pool {} delete: could not remove snapshot {} ({}); remove it by hand",
                            store.getId(), s.getName(), e.getMessage());
                }
            }
        } catch (Exception e) {
            LOG.warn("Lightbits pool {} delete: cluster-side cleanup incomplete ({}); "
                    + "check the cluster for leftover cs-<environment>-p{}-* objects", store.getId(), e.getMessage(), store.getId());
        }
    }

    @Override
    public boolean migrateToObjectStore(DataStore store) {
        return false;
    }

    @Override
    public void updateStoragePool(StoragePool storagePool, Map<String, String> details) {
        // capacity is refreshed from the cluster via the driver's stats; nothing to do here yet
    }

    @Override
    public void enableStoragePool(DataStore store) {
        dataStoreHelper.enable(store);
    }

    @Override
    public void disableStoragePool(DataStore store) {
        dataStoreHelper.disable(store);
    }

    @Override
    public void changeStoragePoolScopeToZone(DataStore store, ClusterScope clusterScope, Hypervisor.HypervisorType hypervisorType) {
        throw new UnsupportedOperationException("Lightbits plugin: scope change not supported yet");
    }

    @Override
    public void changeStoragePoolScopeToCluster(DataStore store, ClusterScope clusterScope, Hypervisor.HypervisorType hypervisorType) {
        throw new UnsupportedOperationException("Lightbits plugin: scope change not supported yet");
    }
}
