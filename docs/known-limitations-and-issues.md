# Known limitations and issues

This page lists what to know before and while running the Lightbits CloudStack plugin: the
limitations of the current release, and the issues known in it, each with what to do. It is
kept current between releases; the release notes in [CHANGELOG.md](../CHANGELOG.md) record
what was known at each release.

- [Limitations](#limitations): how the plugin works today, by design or because of the
  platform. Plan for these.
- [Known issues](#known-issues): rare cases seen only in lab tests that inject failures at
  precise moments. Most deployments will never meet them; each has a workaround.

## Limitations

### General

- **KVM only.** Other CloudStack hypervisors are not supported.
- **Resize with the VM stopped, grow only.** CloudStack does not allow online resize of managed
  KVM disks for out-of-tree storage, and Lightbits volumes cannot shrink.
- **Upgrade the agent on every host together with the management server.** A host whose agent
  is older than the management server's plugin does not report what newer options need: with
  `ipAcl=true` its data IP (attaches on it are refused), with `inbandAuth=true` its key (it is
  not registered, or registered one-way for `inbandAuthTwoWay=true`). The management log names
  such hosts.
- **Pool options are not checked when they are set.** CloudStack stores
  `cmk update storagepool details[0].<option>=...` without asking the plugin, so a value other
  than `true` or `false` for `ipAcl`, `inbandAuth` or `qosFromIops` is accepted there. The
  pool's volume operations then fail, naming the option, until the value is corrected.
- **An offering change that keeps the size and IOPS applies its QoS policy later.** CloudStack
  does not call the storage plugin for it, so the new policy takes effect at the volume's next
  attach, VM start or migration. To apply it at once, detach and attach the volume, stop and
  start (or migrate) the VM, or combine the change with a size increase (INSTALL.md, "QoS
  policy").
- **Attaches and live migrations are slower while a Lightbits node is down.** Before an attach,
  the host connects to the cluster's paths, which waits on the missing node. In the lab, with
  one node of three cut off, an attach took up to about 15 seconds longer and a live migration
  about 22 seconds instead of 4 to 6. No operation failed, and the times return to normal once
  the node is back.
- **No volume migration between a Lightbits pool and another pool.** Moving a volume into a
  Lightbits pool, out of one, or between two Lightbits pools (`migrateVolume`, or
  `migrateVirtualMachineWithVolume` with a volume mapped to another pool) is not supported.
  CloudStack refuses some of these moves itself; the others fail. Do not start them: a failed
  move of a running VM's disk into a Lightbits pool can leave a volume on the cluster and a
  CloudStack volume record in the `Migrating` state. To move data, copy it inside the guest
  to a new volume on the target pool. Live migration of a VM between hosts, with its volumes
  staying on their Lightbits pool, is supported. Volume migration to and from Lightbits pools
  is considered as a future capability.
- **No template from a volume or a snapshot, and no volume download.** Creating a template
  from a volume on a Lightbits pool or from a snapshot of one (`createTemplate`), and
  downloading a volume (`extractVolume`), are not supported: CloudStack cannot copy a disk
  from a Lightbits pool to secondary storage, and these calls fail. Do not start them: a
  failed template from a snapshot can leave that snapshot in a state in which CloudStack
  does not delete it. Snapshots themselves, reverting to one and creating a volume from
  one are supported and stay on the Lightbits cluster. To reuse a disk image, create a
  volume from a snapshot; to take data out of a pool, copy it inside the guest. Like
  volume migration, copying from a Lightbits pool to secondary storage is considered as a
  future capability.
- **Volume statistics pause for a minute after a failed read.** If the Lightbits API does not
  answer, the plugin stops reading that pool's statistics for 60 seconds and reports the last
  figures; a volume with no earlier figure reports an error for that round. Running VMs and
  volume I/O are not affected.

### Volume IP ACL (`ipAcl=true`)

- **Turning it off leaves the IP ACLs in place.** The plugin stops updating them, so a volume
  attached on another host afterwards is refused. Before turning it off, have the cluster admin
  set `--ip-acl ALLOW_ANY` on the pool's volumes.
- **Hosts the plugin does not know.** A volume whose access list holds a host added by hand on
  the cluster, or a host that has not reconnected since the option was turned on, keeps its IP
  ACL as it is until every host's addresses are known; the management log says so.

### In-band authentication (`inbandAuth=true`, `inbandAuthTwoWay=true`)

Read INSTALL.md ("In-band authentication") before turning on enforcement on the cluster.

- **Reconnect hosts before enforcement.** Paths a host made before the option was on, or before
  its key changed, keep working until they reconnect; once the cluster enforces
  authentication, that reconnect fails. The management log lists such hosts; put each in
  maintenance and reconnect it first.
- **One project per host on a cluster.** A host can be a trusted host in only one project of a
  cluster. With in-band pools in several projects of the same cluster, the first pool owns the
  host's registration and the others report the host not ready; their volumes still work.
- **Existing trusted hosts keep their settings.** A host that was already a trusted host with
  `authRequired=false` keeps it (the management log names it); the cluster admin sets
  `--auth-required=true` when the rollout is done.
- **One host NQN per host.** Every KVM host must have its own `/etc/nvme/hostnqn`. Hosts
  installed from the same image can share one; the cluster keeps one key per host NQN, so the
  host that registers last replaces the other's key, and the other host is refused at its next
  reconnect. Give each such host its own NQN (`nvme gen-hostnqn > /etc/nvme/hostnqn`) before
  adding it to CloudStack.
- **The host NQN must match.** A host whose `/etc/nvme/hostnqn` no longer matches the NQN
  CloudStack keeps for it is not registered, and the pool reports it not ready, until the two
  are reconciled.
- **Key files are root-only.** The agent refuses a key directory not owned by root and replaces
  a key file owned by another user, or a symbolic link, with a new key; the host is not ready
  until it reconnects.
- **Turning it off** leaves the trusted hosts on the cluster and the keys on the hosts. The
  cluster admin turns enforcement off first, or hosts keep needing their keys.
- **What two-way checks.** Two-way authentication checks the cluster on connections the
  cluster authenticates, that is, once enforcement is on. Like any Linux NVMe/TCP host, the
  host also accepts a target that does not ask for authentication, so two-way complements an
  isolated storage network rather than replacing it (INSTALL.md, "What two-way checks").
- **Two-way for all pools of a cluster, or none.** A one-way pool of the same cluster connects
  new paths with the host key only, and its paths also carry the two-way pool's volumes; the
  host is reported not ready for the two-way pool until that pool's next connect moves them.
- **Explicit-allow clusters: a host without volumes is not moved in place.** A cluster
  installed in explicit-allow mode opens its NVMe/TCP ports only to the addresses in a
  volume's IP ACL, so a host that has no volume of the pool attached cannot open a new path.
  If such a host still has paths made before the option was on (for example after its last
  VM migrated away), the agent cannot replace them in place (its log says the new path could
  not be made, `Connection timed out`), the pool reports the host not ready, and after
  enforcement is on these idle paths stay `connecting` at their next reconnect. No volume is
  affected. Put the host in maintenance and reconnect it (INSTALL.md, "In-band
  authentication"); hosts with a volume of the pool attached are moved in place as usual
  (with native NVMe multipath; without it a host is moved in maintenance in any case).

## Known issues

These cases are rare. Each was seen only in lab tests that inject failures at precise moments
(a storage node cut off, a management server or agent stopped in the middle of an operation,
the database failing during a host removal), and none affects the data of volumes in use.

### Volume delete reported failed right after a storage node failure

- **Symptom:** deleting a volume fails after about two minutes, and the volume stays in
  CloudStack in the `Destroy` state.
- **When it can happen:** in the first minutes after a Lightbits node goes down, when the
  cluster takes longer than usual to finish the delete.
- **Impact:** none on other volumes; the cluster completes the delete it accepted.
- **Workaround:** delete the volume again a little later; it completes.

### Previous host still in a volume's access list after an interrupted live migration

- **Symptom:** after a live migration, a volume's host access list (`lbcli get volume`) still
  names the host the VM left, as well as the host it runs on.
- **When it can happen:** if the management server stops during the live migration, after the
  VM has moved but before the previous host is removed from the list.
- **Impact:** none on the VM, which runs and writes on its new host. Until the list is
  corrected, the previous host is still allowed to connect to the volume.
- **Workaround:** stop and start the VM (a VM start leaves only the VM's host in each of its
  volumes' lists, unless the plugin could not read the VM during the start), or migrate it back
  to the previous host. Afterwards, check that each volume's list holds no host other than the
  VM's current host. If another host is still there, or to correct it without moving the VM, set
  each volume's list to the VM's host on the cluster:
  `lbcli update volume --project-name=<project> --uuid=<volume uuid> --acl <NQN of the VM's host>`.
  With `ipAcl=true`, also set the volume's IP list to the VM's host's data IPs (host detail
  `lightbits.dataips.<pool id>`) in the same command: `--ip-acl <data IPs of the VM's host>`.

### Unused object left on the cluster after a management server crash

- **Symptom:** a volume shows as `Allocated` in CloudStack and attaching it fails with "Unable
  to find suitable primary storage", or a new snapshot shows as `Error`. After CloudStack
  removes the volume or snapshot, a Lightbits object with its uuid stays on the cluster.
- **When it can happen:** if the management server stops within a second or two of creating a
  new volume for an attach, or of taking a snapshot.
- **Impact:** the object uses capacity on the cluster; nothing else.
- **Workaround:**
  1. Delete the volume in CloudStack and create a new one if it is still needed.
  2. Remove the leftover from the cluster:
     `lbcli delete volume --project-name=<project> --name=<name>` (or `lbcli delete snapshot`).
  Before deleting a `cs-<environment>-p<poolId>-<uuid>` object, check that its uuid is not in
  use: not a volume, not a snapshot, and not a template (the pool's copy of a template is named
  after the template's uuid). A name ending in `-src` belongs to the clone of the same name
  without `-src`, such as a VM's root disk; keep it while that clone exists. Look the uuid up
  directly (a full list is paged, 500 items per page by default) as a CloudStack root admin
  (other accounts see only part), and include project resources and system VMs:
  - `cmk list volumes id=<uuid> listall=true listsystemvms=true`
  - `cmk list snapshots id=<uuid> listall=true`, and the same with `snapshottype=GROUP`
    (disk snapshots taken as part of an instance snapshot)
  - `cmk list templates id=<uuid> templatefilter=all`

  Run each also with `projectid=-1`. The object is unused only if every lookup answers with
  an empty result or with "Invalid parameter id value" (a uuid CloudStack does not know). If a
  lookup fails in any other way (a timeout, an authentication or permission error), stop and
  retry; do not delete the object.

### Host removal not finished after a database failure

- **Symptom:** a removed host is still in the volumes' access lists or in the cluster's trusted
  hosts, and the management log reports a pending revocation that could not be saved.
- **When it can happen:** if the database fails while the host is being removed and the
  management server handling the removal is then lost as well, or restarts and cannot read
  the local copy it keeps of such revocations
  (`/var/lib/cloudstack/lightbits/pending-revocations`).
- **Workaround:** keep the removed machine fenced and remove its access by hand (INSTALL.md,
  "Removing a host").

### A removed host is still trusted or still in an access list after a removal that overlapped its own operations

- **Symptom:** after a host is removed from CloudStack, the cluster still lists it as a trusted
  host of the project, or one volume's host access list still names its NQN.
- **When it can happen:** in two narrow cases. A host is removed while its very first connect
  to the pool is still waiting for the agent's answer, so the removal does not yet know the
  host's NQN. Or a volume attach for the host runs for more than ten minutes because the
  Lightbits API keeps timing out, the removal goes ahead without it, and the attach then
  cannot take its own entry out again.
- **Impact:** the removed machine is still allowed to connect, to the volume concerned or, with
  in-band authentication, with its key.
- **Workaround:** after removing a host, check the cluster and remove what is left by hand
  (INSTALL.md, "Removing a host"). Keep the removed machine fenced until then.

### A pool keeps an older key after an agent failure during key rotation

- **Symptom:** after a key rotation, a path of a pool reconnects and is refused.
- **When it can happen:** if the agent fails during a key rotation of another pool of the same
  cluster and project, on a host that connected the pool before the cluster's identity could be
  read.
- **Workaround:** reconnect the host (maintenance, cancel maintenance, reconnect).

### A host uses its host-wide keys after two connects at the same moment

- **Symptom:** a host of an in-band pool authenticates with its host-wide keys and not with
  the keys it holds for that pool's cluster; with enforcement on, a reconnect of a path can be
  refused.
- **When it can happen:** if the same host connects to the pool twice at almost the same
  moment and the first of the two could not read the cluster's identity from the Lightbits
  API.
- **Workaround:** reconnect the host (maintenance, cancel maintenance, reconnect).

### Short waits that defer work to the next host connect

In a few places the plugin waits for a lock and, if another operation holds it too long,
leaves the work to the next host connect and logs it:

- a host connect that waits more than 120 s for the host's in-band lock leaves the key
  registration to the next connect;
- a host removal that waits more than 120 s for the pool's IP ACL lock removes the host's NQN
  from the access lists (which already refuses it) and leaves its address until the volume's
  next attach, migration or host connect;
- a host added back with the NQN of a removed host that waits more than 60 s records the host
  at its next connect; until then volumes cannot be attached to it.

**Workaround:** reconnect the host if the log reports a deferred step.

## Reporting an issue

Open an issue on this repository with the plugin, Lightbits and CloudStack versions and the
relevant lines of the management server and agent logs (remove keys and tokens first).
