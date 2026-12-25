package net.sf.hajdbc.state.health;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import net.sf.hajdbc.DatabaseCluster;
import net.sf.hajdbc.MockDatabase;
import net.sf.hajdbc.balancer.Balancer;
import net.sf.hajdbc.distributed.Member;
import net.sf.hajdbc.distributed.jgroups.AddressMember;
import net.sf.hajdbc.exception.StartFailException;
import net.sf.hajdbc.lock.LockManager;
import net.sf.hajdbc.state.distributed.DistributedStateManager;
import net.sf.hajdbc.state.distributed.NodeState;
import net.sf.hajdbc.util.HaJdbcPaths;

import org.jgroups.Address;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.jgroups.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ClusterHealthImplTest
{
	@Rule
	public final TemporaryFolder temporaryFolder = new TemporaryFolder();

	private String originalAppRoot;
	private String originalMountsFile;
	private String originalManagerFsIpFile;

	@Before
	public void setAppRoot() throws Exception
	{
		this.originalAppRoot = System.getProperty("app.root");
		this.originalMountsFile = System.getProperty(HaJdbcPaths.MOUNTS_FILE_PROPERTY);
		this.originalManagerFsIpFile = System.getProperty(HaJdbcPaths.MANAGER_FS_IP_FILE_PROPERTY);
		File root = this.temporaryFolder.newFolder("app-root");
		System.setProperty("app.root", root.getAbsolutePath());
	}

	@After
	public void restoreAppRoot()
	{
		if (this.originalAppRoot == null)
		{
			System.clearProperty("app.root");
		}
		else
		{
			System.setProperty("app.root", this.originalAppRoot);
		}
		restore(HaJdbcPaths.MOUNTS_FILE_PROPERTY, this.originalMountsFile);
		restore(HaJdbcPaths.MANAGER_FS_IP_FILE_PROPERTY, this.originalManagerFsIpFile);
	}

	@Test
	public void pairRequiresFreshMountedTokenEvenBeforeWatchdogRuns() throws Exception
	{
		Path mounts = temporaryFolder.newFile("mounts").toPath();
		Path volume = temporaryFolder.newFolder("volume").toPath();
		Path token = Files.createDirectory(volume.resolve(".sconf")).resolve("cluster-health-test.token");
		System.setProperty(HaJdbcPaths.MOUNTS_FILE_PROPERTY, mounts.toString());
		DistributedStateManager manager = stateManager();
		when(manager.getDatabaseCluster().getNodeCount()).thenReturn(2);
		ClusterHealthImpl health = new ClusterHealthImpl(manager);
		try {
			FileTime original = Files.getLastModifiedTime(mounts);
			Files.write(token, java.util.Arrays.asList("1742", "0"));
			Files.write(mounts, Collections.singletonList("none " + volume + " ext4 rw 0 0"));
			Files.write(PathHelper.helper.get("cluster-health-test.token"), java.util.Arrays.asList("964823", "0"));
			NodeHealth waiting = health.getNodeHealth();
			Assert.assertEquals(964823, waiting.getLocal());
			Assert.assertFalse(waiting.isValidLocal());
			Assert.assertFalse(waiting.isEmpty());
			Files.write(mounts, Collections.singletonList("none " + volume + " LeoFS rw 0 0"));
			Files.setLastModifiedTime(mounts, original);
			Assert.assertTrue(health.getNodeHealth().isValidLocal());
			FileTime stamp = Files.getLastModifiedTime(token);
			Files.write(token, java.util.Arrays.asList("1653900", "0"));
			Files.setLastModifiedTime(token, stamp);
			NodeHealth behind = health.getNodeHealth();
			Assert.assertEquals(1653900, behind.getArbiter());
			Assert.assertFalse(behind.isValidLocal());
			Files.write(mounts, Collections.<String>emptyList());
			Assert.assertEquals(-1L, health.getNodeHealth().getArbiter());
		} finally { health.stop(); }
	}

	@Test
	public void missingOrUnreadableArbitrationNeverReusesPositiveToken() throws Exception
	{
		Path mounts = temporaryFolder.newFile("mounts").toPath();
		Path volume = temporaryFolder.newFolder("volume").toPath();
		Path token = Files.createDirectory(volume.resolve(".sconf")).resolve("proof.token");
		System.setProperty(HaJdbcPaths.MOUNTS_FILE_PROPERTY, mounts.toString());
		Files.write(mounts, Collections.singletonList("none " + volume + " LeoFS rw 0 0"));
		Arbiter arbiter = new Arbiter("proof");
		arbiter.updateShared(10);
		arbiter.retryShared(() -> true);
		Assert.assertEquals(10, arbiter.sharedToken());
		for (String bad : java.util.Arrays.asList("1", "1\n", "1\n2\n", "1\n0\n3\n", "-1\n0\n")) {
			Files.write(token, bad.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
			Assert.assertEquals(-1, arbiter.sharedToken());
		}
		Files.write(token, new byte[0]);
		Assert.assertEquals(-1, arbiter.sharedToken());
		Files.write(token, Collections.singletonList("broken"));
		Assert.assertEquals(-1, arbiter.sharedToken());
		Files.delete(token);
		Files.createDirectory(token);
		Assert.assertEquals(-1, arbiter.sharedToken());
		Files.delete(token);
		Assert.assertEquals(-1, arbiter.sharedToken());
		Files.write(token, java.util.Arrays.asList("23", "0"));
		Assert.assertEquals(23, arbiter.sharedToken());
		Files.delete(mounts);
		arbiter.updateShared(24);
		arbiter.retryShared(() -> true);
		Assert.assertEquals(24, arbiter.getLocalTokenStore().getToken());
		Assert.assertEquals("23", Files.readAllLines(token).get(0));
		Assert.assertEquals(-1, arbiter.sharedToken());
		Files.write(mounts, Collections.singletonList("none " + volume + " LeoFS rw 0 0"));
		arbiter.retryShared(() -> false);
		Assert.assertEquals(23, arbiter.sharedToken());
		arbiter.retryShared(() -> true);
		Assert.assertEquals(24, arbiter.sharedToken());
		Files.write(token, java.util.Arrays.asList("30", "0"));
		arbiter.updateShared(25);
		arbiter.retryShared(() -> true);
		Assert.assertEquals(30, arbiter.sharedToken());
	}

	@Test
	@SuppressWarnings("unchecked")
	public void newerSharedTokenVetoesStaleSoleHostDuringColdStart() throws Exception
	{
		Member a = new AddressMember(UUID.randomUUID());
		NodeHealth node = new NodeHealth();
		node.setLocal(100);
		node.setLastOnlyHost(true);
		node.setArbiter(120);
		DistributedStateManager manager = stateManager();
		when(manager.getDatabaseCluster().getNodeCount()).thenReturn(2);
		when(manager.getMembers()).thenReturn(Collections.singletonList(a));
		when(manager.executeAll(org.mockito.Matchers.any(NodeHealthCommand.class)))
			.thenReturn(new java.util.HashMap<>(Collections.singletonMap(a, node)));
		ClusterHealthImpl health = new ClusterHealthImpl(manager);
		String hosts = "jgroups.tcpping.initial_hosts", previous = System.getProperty(hosts);
		try {
			System.setProperty(hosts, ",");
			Method elect = ClusterHealthImpl.class.getDeclaredMethod("doElect", long.class);
			elect.setAccessible(true);
			long begin = System.nanoTime() - java.util.concurrent.TimeUnit.SECONDS.toNanos(12);
			Assert.assertNotNull(elect.invoke(health, begin)); // 旧版本响应
			node.setLocalDatabaseActive(false);
			Assert.assertNull(elect.invoke(health, begin));
			node.setArbiter(-1);
			Assert.assertNull(elect.invoke(health, begin)); // 已见过的冲突不能因读失败而消失
			Assert.assertTrue(new LocalTokenStore("cluster-health-test.token").hasConflict());
		} finally {
			restore(hosts, previous);
			health.stop();
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	public void completePairPrefersHigherProgressBeforePartialArbitration() throws Exception
	{
		Member a = new AddressMember(UUID.randomUUID()), b = new AddressMember(UUID.randomUUID());
		NodeHealth slow = new NodeHealth(), newer = new NodeHealth();
		slow.setLocal(6664); slow.setArbiter(6664);
		newer.setLocal(6901); newer.setArbiter(-1); newer.setLastOnlyHost(true);
		java.util.Map<Member, NodeHealth> replies = new java.util.LinkedHashMap<>();
		DistributedStateManager manager = stateManager();
		when(manager.getDatabaseCluster().getNodeCount()).thenReturn(2);
		when(manager.getMembers()).thenReturn(java.util.Arrays.asList(a, b));
		when(manager.executeAll(org.mockito.Matchers.any(NodeHealthCommand.class))).thenReturn(replies);
		ClusterHealthImpl health = new ClusterHealthImpl(manager);
		String hosts = "jgroups.tcpping.initial_hosts", previous = System.getProperty(hosts);
		try {
			System.setProperty(hosts, ","); // 只验证已收齐响应后的决策，不进行真实网络探测。
			Method elect = ClusterHealthImpl.class.getDeclaredMethod("doElect", long.class);
			elect.setAccessible(true);
			long begin = System.nanoTime() - java.util.concurrent.TimeUnit.SECONDS.toNanos(12);
			replies.put(a, slow); replies.put(b, newer);
			// 旧版优先使用有效仲裁，即使另一端 token 更大。
			Assert.assertEquals(a, ((java.util.Map.Entry) elect.invoke(health, begin)).getKey());
			newer.setLocalDatabaseActive(false);
			Assert.assertEquals(a, ((java.util.Map.Entry) elect.invoke(health, begin)).getKey());
			slow.setLocalDatabaseActive(false);
			Assert.assertEquals(b, ((java.util.Map.Entry) elect.invoke(health, begin)).getKey());
			replies.remove(a); replies.put(a, slow);
			newer.setLastOnlyHost(false);
			slow.setLastOnlyHost(true); slow.setArbiter(-1);
			// 模拟 3.6.x 成员。无有效仲裁时仍优先上次单主。
			NodeHealth legacy = new NodeHealth();
			legacy.setLocal(6664); legacy.setArbiter(-1); legacy.setLastOnlyHost(true);
			replies.put(a, legacy);
			Assert.assertEquals(a, ((java.util.Map.Entry) elect.invoke(health, begin)).getKey());
			replies.put(a, slow);
			Assert.assertNull(elect.invoke(health, begin));
			slow.setLastOnlyHost(false);
			Assert.assertEquals(b, ((java.util.Map.Entry) elect.invoke(health, begin)).getKey());
			// doElect 只返回候选，实际收到主机确认后才解除跨启动的单机限制。
			when(manager.getLocal()).thenReturn(b);
			when(manager.getDatabaseCluster().getLocalDatabase()).thenReturn(mock(net.sf.hajdbc.Database.class));
			health.host(b, 6901);
			Assert.assertFalse(new LocalTokenStore("cluster-health-test.token").hasConflict());
			newer.setLocal(-1);
			Assert.assertNull(elect.invoke(health, begin));
			newer.setLocal(6901);
			for (net.sf.hajdbc.state.distributed.NodeState state : java.util.Arrays.asList(
					net.sf.hajdbc.state.distributed.NodeState.host, net.sf.hajdbc.state.distributed.NodeState.backup)) {
				slow.setState(state);
				Assert.assertEquals(a, ((java.util.Map.Entry) elect.invoke(health, begin)).getKey());
			}
			slow.setState(net.sf.hajdbc.state.distributed.NodeState.offline);
			newer.setRecoveryEligible(false);
			Assert.assertEquals(a, ((java.util.Map.Entry) elect.invoke(health, begin)).getKey());
		} finally {
			restore(hosts, previous);
			health.stop();
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	public void equalProgressUsesUniqueSoleHostRegardlessOfOrderAndConflictingFlagsWait() throws Exception
	{
		Member a = new AddressMember(UUID.randomUUID()), b = new AddressMember(UUID.randomUUID());
		NodeHealth old = new NodeHealth(), last = new NodeHealth();
		for (NodeHealth n : java.util.Arrays.asList(old, last)) {
			n.setLocalDatabaseActive(false);
			n.setLocal(100);
			n.setArbiter(100);
		}
		last.setLastOnlyHost(true);
		java.util.Map<Member, NodeHealth> replies = new java.util.LinkedHashMap<>();
		DistributedStateManager manager = stateManager();
		when(manager.getDatabaseCluster().getNodeCount()).thenReturn(2);
		when(manager.getMembers()).thenReturn(java.util.Arrays.asList(a, b));
		when(manager.executeAll(org.mockito.Matchers.any(NodeHealthCommand.class))).thenReturn(replies);
		ClusterHealthImpl health = new ClusterHealthImpl(manager);
		String hosts = "jgroups.tcpping.initial_hosts", previous = System.getProperty(hosts);
		try {
			System.setProperty(hosts, ",");
			Method elect = ClusterHealthImpl.class.getDeclaredMethod("doElect", long.class);
			elect.setAccessible(true);
			long begin = System.nanoTime() - TimeUnit.SECONDS.toNanos(12);
			replies.put(a, old); replies.put(b, last);
			for (int i = 0; i < 2; i++) {
				Assert.assertEquals(b, ((java.util.Map.Entry) elect.invoke(health, begin)).getKey());
				old.setLastOnlyHost(true);
				Assert.assertNull(elect.invoke(health, begin));
				last.setLocal(99);
				Assert.assertNull(elect.invoke(health, begin));
				old.setLastOnlyHost(false); last.setLocal(100);
				replies.put(a, replies.remove(a));
			}
			// 等待选主锁的一端可能先退出。仅剩的低进度单主不能靠缩小后的视图推翻冲突。
			old.setLocal(101);
			Assert.assertNull(elect.invoke(health, begin));
			replies.remove(a);
			when(manager.getMembers()).thenReturn(Collections.singletonList(b));
			long expired = System.nanoTime() - TimeUnit.MINUTES.toNanos(4);
			Assert.assertNull(elect.invoke(health, begin));
			Assert.assertNull(elect.invoke(health, expired));
			// 双端重新到齐且证据一致，允许正常选主。
			when(manager.getMembers()).thenReturn(java.util.Arrays.asList(a, b));
			replies.put(a, old);
			last.setLocal(101);
			Assert.assertEquals(b, ((java.util.Map.Entry) elect.invoke(health, begin)).getKey());
		} finally { restore(hosts, previous); health.stop(); }
	}

	@Test(timeout = 10000)
	public void conflictSeenDuringStartupDelayMustSurviveViewShrink() throws Exception
	{
		assertConflictSurvivesViewShrink(",", System.nanoTime());
	}

	@Test(timeout = 10000)
	public void partialTcpProbeMustNotEraseTwoConflictingReplies() throws Exception
	{
		try (java.net.ServerSocket listener = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
			assertConflictSurvivesViewShrink("127.0.0.1[" + listener.getLocalPort() + "]",
				System.nanoTime() - TimeUnit.SECONDS.toNanos(12));
		}
	}

	@SuppressWarnings("unchecked")
	private void assertConflictSurvivesViewShrink(String initialHosts, long begin) throws Exception
	{
		Member a = new AddressMember(UUID.randomUUID()), b = new AddressMember(UUID.randomUUID());
		DistributedStateManager manager = stateManager();
		when(manager.getDatabaseCluster().getNodeCount()).thenReturn(2);
		when(manager.getLocal()).thenReturn(b);
		when(manager.getMembers()).thenReturn(java.util.Arrays.asList(a, b));
		java.util.Map<Member, NodeHealth> replies = new java.util.LinkedHashMap<>();
		NodeHealth higher = new NodeHealth(), sole = new NodeHealth();
		higher.setLocalDatabaseActive(false);
		higher.setLocal(100);
		sole.setLocalDatabaseActive(false);
		sole.setLocal(99);
		sole.setLastOnlyHost(true);
		replies.put(a, higher);
		replies.put(b, sole);
		when(manager.executeAll(org.mockito.Matchers.any(NodeHealthCommand.class))).thenReturn(replies);
		ClusterHealthImpl health = new ClusterHealthImpl(manager);
		String hosts = "jgroups.tcpping.initial_hosts", previous = System.getProperty(hosts);
		try {
			System.setProperty(hosts, ",");
			Method elect = ClusterHealthImpl.class.getDeclaredMethod("doElect", long.class);
			elect.setAccessible(true);
			// 混跑和无冲突双机都要保留等待期，不能产生冲突标记。
			NodeHealth legacy = new NodeHealth();
			legacy.setLocal(100);
			replies.put(a, legacy);
			Assert.assertNull(elect.invoke(health, System.nanoTime()));
			replies.put(a, higher);
			higher.setLocal(99);
			Assert.assertNull(elect.invoke(health, System.nanoTime()));
			Assert.assertFalse(new LocalTokenStore("cluster-health-test.token").hasConflict());
			higher.setLocal(100);
			// 两个健康回复已到达，即使还在等待期内或 TCP 探测只连通一个端口也不能丢失冲突。
			System.setProperty(hosts, initialHosts);
			Assert.assertNull(elect.invoke(health, begin));
			System.setProperty(hosts, ",");
			replies.remove(a);
			when(manager.getMembers()).thenReturn(Collections.singletonList(b));
			Assert.assertNull(elect.invoke(health, System.nanoTime() - TimeUnit.SECONDS.toNanos(12)));
			Assert.assertTrue(new LocalTokenStore("cluster-health-test.token").hasConflict());
		} finally { restore(hosts, previous); health.stop(); }
	}

	@Test(timeout = 10000)
	@SuppressWarnings("unchecked")
	public void conflictNotifiedToWaitingPeerSurvivesManagerRestartUntilPairAgrees() throws Exception
	{
		Member a = new AddressMember(UUID.randomUUID()), b = new AddressMember(UUID.randomUUID());
		DistributedStateManager manager = stateManager();
		when(manager.getDatabaseCluster().getNodeCount()).thenReturn(2);
		when(manager.getDatabaseCluster().getLocalDatabase()).thenReturn(mock(net.sf.hajdbc.Database.class));
		when(manager.getLocal()).thenReturn(b);
		LocalTokenStore progress = new LocalTokenStore("cluster-health-test.token");
		progress.update(99);
		progress.setOnlyHost(true);
		ClusterHealthImpl waiting = new ClusterHealthImpl(manager);
		try {
			when(manager.getHealth()).thenReturn(waiting);
			new NodeHealthCommand().execute(manager);
			Assert.assertFalse(progress.hasConflict());
			new NodeHealthCommand(true).execute(manager);
			new NodeHealthCommand(true).execute(manager);
			Assert.assertTrue(progress.hasConflict());
		} finally { waiting.stop(); }
		ClusterHealthImpl restarted = new ClusterHealthImpl(manager);
		String hosts = "jgroups.tcpping.initial_hosts", previous = System.getProperty(hosts);
		try {
			System.setProperty(hosts, ",");
			Method elect = ClusterHealthImpl.class.getDeclaredMethod("doElect", long.class);
			elect.setAccessible(true);
			long begin = System.nanoTime() - TimeUnit.SECONDS.toNanos(12);
			java.util.Map<Member, NodeHealth> replies = new java.util.LinkedHashMap<>();
			NodeHealth local = restarted.getNodeHealth(), peer = new NodeHealth();
			local.setLocalDatabaseActive(false);
			replies.put(b, local);
			when(manager.getMembers()).thenReturn(Collections.singletonList(b));
			when(manager.executeAll(org.mockito.Matchers.any(NodeHealthCommand.class))).thenReturn(replies);
			Assert.assertNull(elect.invoke(restarted, begin));
			Assert.assertEquals(99, progress.getToken());
			Assert.assertTrue(progress.isOnlyHost());
			when(manager.getMembers()).thenReturn(java.util.Arrays.asList(a, b));
			peer.setLocalDatabaseActive(false);
			peer.setLocal(100);
			peer.setRecoveryEligible(false);
			replies.put(a, peer);
			Assert.assertNull(elect.invoke(restarted, begin));
			peer.setRecoveryEligible(true);
			peer.setLocal(99);
			Assert.assertEquals(b, ((java.util.Map.Entry) elect.invoke(restarted, begin)).getKey());
			restarted.host(b, 99);
			Assert.assertFalse(progress.hasConflict());
		} finally { restore(hosts, previous); restarted.stop(); }
	}

	@Test(timeout = 10000)
	@SuppressWarnings("unchecked")
	public void readyBeforeElectionPreservesSoleHostEvidence() throws Exception
	{
		DistributedStateManager manager = stateManager("192.0.2.1");
		DatabaseCluster cluster = manager.getDatabaseCluster();
		when(cluster.getNodeCount()).thenReturn(2);
		when(cluster.getLocalDatabase()).thenReturn(mock(net.sf.hajdbc.Database.class));
		ClusterHealthImpl health = new ClusterHealthImpl(manager);
		try {
			LocalTokenStore progress = new LocalTokenStore("cluster-health-test.token");
			progress.update(99);
			progress.setOnlyHost(true);
			health.setState(net.sf.hajdbc.state.distributed.NodeState.ready);
			Method tick = ClusterHealthImpl.class.getDeclaredMethod("watchNotHostNode");
			tick.setAccessible(true);
			tick.invoke(health);
			Assert.assertTrue(health.getNodeHealth().isLastOnlyHost());
			Assert.assertEquals(99, progress.getToken());
		} finally { health.stop(); }
	}

	@Test(timeout = 20000)
	@SuppressWarnings("unchecked")
	public void removingStandbyMustMarkHostBeforeNextTick() throws Exception { checkRemoval(false, false); }

	@Test(timeout = 20000)
	public void disputedRemovalMustMarkHostBeforeNextTick() throws Exception { checkRemoval(true, false); }

	@Test(timeout = 20000)
	public void failedMarkerStillIsolatesReplicaAndRetries() throws Exception { checkRemoval(true, true); }

	@SuppressWarnings({"rawtypes", "unchecked"})
	private void checkRemoval(boolean disputed, boolean fail) throws Exception
	{
		DistributedStateManager manager = stateManager();
		Member local = new AddressMember(UUID.randomUUID());
		when(manager.getLocal()).thenReturn(local);
		MockDatabase a = new MockDatabase("a"), b = new MockDatabase("b");
		a.setLocal(true);
		a.setActive(true);
		b.setActive(true);
		net.sf.hajdbc.DatabaseClusterConfiguration config = mock(net.sf.hajdbc.DatabaseClusterConfiguration.class);
		java.util.concurrent.ConcurrentMap<String, MockDatabase> databases = new java.util.concurrent.ConcurrentHashMap<>();
		databases.put("a", a);
		databases.put("b", b);
		when(config.getDatabaseMap()).thenReturn(databases);
		net.sf.hajdbc.sql.DatabaseClusterImpl cluster = org.mockito.Mockito.spy(
				new net.sf.hajdbc.sql.DatabaseClusterImpl("pair", config, null));
		org.mockito.Mockito.doReturn(a).when(cluster).getLocalDatabase();
		when(manager.getDatabaseCluster()).thenReturn(cluster);
		when(manager.getLocalStateManager()).thenReturn(mock(net.sf.hajdbc.state.StateManager.class));
		Balancer routes = new net.sf.hajdbc.balancer.simple.SimpleBalancerFactory().createBalancer(new HashSet<>(databases.values()));
		for (String name : new String[]{"stateManager", "balancer", "protectedH2Pair"}) {
			Field f = net.sf.hajdbc.sql.DatabaseClusterImpl.class.getDeclaredField(name);
			f.setAccessible(true);
			f.set(cluster, name.equals("stateManager") ? manager : name.equals("balancer") ? routes : Boolean.TRUE);
		}
		ClusterHealthImpl health = new ClusterHealthImpl(manager);
		when(manager.getHealth()).thenReturn(health);
		when(manager.getMembers()).thenReturn(java.util.Arrays.asList(local, new AddressMember(UUID.randomUUID())));
		when(manager.getActiveDatabases()).thenReturn(new HashSet<>(databases.keySet()));
		LocalTokenStore token = new LocalTokenStore("pair.token");
		token.update(100);
		try {
			health.host(local, 100);
			Assert.assertTrue(health.isHost());
			Assert.assertFalse(token.isOnlyHost());
			Path path = token.getPath(), saved = path.resolveSibling("saved");
			if (fail) {
				Files.move(path, saved);
				Files.createDirectory(path);
			}
			Assert.assertTrue(disputed ? cluster.deactivateH2Replica(b, "a", -1) : cluster.deactivate(b, manager));
			Assert.assertEquals(Collections.singleton(a), routes.getDatabases());
			Method refresh = ClusterHealthImpl.class.getDeclaredMethod("refreshSoleHost");
			refresh.setAccessible(true);
			if (fail) {
				refresh.invoke(health);
				Files.delete(path);
				Files.move(saved, path);
				refresh.invoke(health);
			}
			Assert.assertTrue("Single route published without sole-host marker", token.isOnlyHost());
			// 活动库通知仍滞后，下一轮也不能清除单主证据。
			refresh.invoke(health);
			Assert.assertTrue(token.isOnlyHost());
			Assert.assertEquals(100, token.getToken());
		} finally { health.stop(); }
	}

	@Test(timeout = 20000)
	@SuppressWarnings("unchecked")
	public void stoppedBackupCannotClearSuccessorMarker() throws Exception
	{
		DistributedStateManager oldManager = stateManager(), nextManager = stateManager();
		Member local = new AddressMember(UUID.randomUUID());
		when(oldManager.getDatabaseCluster().getNodeCount()).thenReturn(2);
		when(nextManager.getDatabaseCluster().getNodeCount()).thenReturn(2);
		when(nextManager.getLocal()).thenReturn(local);
		when(nextManager.getDatabaseCluster().getLocalDatabase()).thenReturn(mock(net.sf.hajdbc.Database.class));
		ClusterHealthImpl old = new ClusterHealthImpl(oldManager);
		ClusterHealthImpl next = new ClusterHealthImpl(nextManager);
		CountDownLatch entered = new CountDownLatch(1), resume = new CountDownLatch(1);
		try {
			old.setState(NodeState.backup);
			when(oldManager.getLocal()).thenAnswer(call -> {
				entered.countDown();
				if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("old round stuck");
				return local;
			});
			java.util.concurrent.Future<?> late = executorService(old, "scheduledService").submit(old);
			Assert.assertTrue(entered.await(5, TimeUnit.SECONDS));
			old.stop();
			next.host(local, 1);
			LocalTokenStore disk = new LocalTokenStore(nextManager.getDatabaseCluster().getId() + ".token");
			Assert.assertTrue(next.isHost() && disk.isOnlyHost());
			resume.countDown();
			late.get(5, TimeUnit.SECONDS);
			Assert.assertTrue("Stopped backup erased successor marker", disk.isOnlyHost());
		} finally { resume.countDown(); old.stop(); next.stop(); }
	}

	@Test(timeout = 20000)
	@SuppressWarnings("unchecked")
	public void solePromotionMustBeDurableBeforeNotificationAndRetryOnFailure() throws Exception
	{
		checkSolePromotion(NodeState.backup);
	}

	@Test(timeout = 20000)
	public void readyWithOneRouteMustPersistBeforePromotionDespiteTwoActiveRecords() throws Exception
	{
		checkSolePromotion(NodeState.ready);
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	private void checkSolePromotion(NodeState initial) throws Exception
	{
		Member local = new AddressMember(UUID.randomUUID());
		DistributedStateManager manager = stateManager();
		DatabaseCluster cluster = manager.getDatabaseCluster();
		when(cluster.getNodeCount()).thenReturn(2);
		MockDatabase primary = new MockDatabase("a");
		primary.setLocal(true);
		primary.setActive(true);
		when(cluster.getLocalDatabase()).thenReturn(primary);
		when(manager.getLocal()).thenReturn(local);
		if (initial == NodeState.ready) {
			when(manager.getMembers()).thenReturn(java.util.Arrays.asList(local, new AddressMember(UUID.randomUUID())));
			when(cluster.getBalancer()).thenReturn(new net.sf.hajdbc.balancer.simple.SimpleBalancerFactory()
					.createBalancer(Collections.singleton(primary)));
		} else {
			when(manager.getMembers()).thenReturn(Collections.singletonList(local));
		}
		// 退群或路由收缩先于活动库记录更新。
		when(manager.getActiveDatabases()).thenReturn(new HashSet<>(java.util.Arrays.asList("a", "b")));
		LocalTokenStore token = new LocalTokenStore(cluster.getId() + ".token");
		token.update(98);
		ClusterHealthImpl health = new ClusterHealthImpl(manager);
		try {
			health.setState(initial);
			Path path = token.getPath();
			Path saved = Files.move(path, path.resolveSibling("saved-token"));
			Files.createDirectory(path);
			health.host(local, 98);
			Assert.assertNull(health.getHost());
			Assert.assertEquals(initial, health.getState());
			verify(cluster, never()).changeState(initial, NodeState.host);
			Files.delete(path);
			Files.move(saved, path);
			org.mockito.Mockito.doAnswer(call -> {
				Assert.assertTrue(token.isOnlyHost());
				Assert.assertEquals(98L, token.getToken());
				return null;
			}).when(cluster).changeState(initial, NodeState.host);
			health.host(local, 98);
			Assert.assertTrue(health.isHost());
			verify(cluster).changeState(initial, NodeState.host);
		} finally { health.stop(); }
	}

	@Test(timeout = 20000)
	@SuppressWarnings("unchecked")
	public void coldStartAfterBackupServedWithMissedTokenMessages() throws Exception
	{
		Member a = new AddressMember(UUID.randomUUID()), b = new AddressMember(UUID.randomUUID());
		DistributedStateManager left = stateManager(), right = stateManager();
		when(left.getDatabaseCluster().getId()).thenReturn("left");
		when(right.getDatabaseCluster().getId()).thenReturn("right");
		when(left.getDatabaseCluster().getNodeCount()).thenReturn(2);
		when(right.getDatabaseCluster().getNodeCount()).thenReturn(2);
		System.setProperty(HaJdbcPaths.MOUNTS_FILE_PROPERTY, temporaryFolder.newFile("mounts").getPath());
		ClusterHealthImpl old = new ClusterHealthImpl(left), promoted = new ClusterHealthImpl(right);
		Method tick = ClusterHealthImpl.class.getDeclaredMethod("updateNewToken");
		tick.setAccessible(true);
		try {
			old.setState(net.sf.hajdbc.state.distributed.NodeState.host);
			promoted.setState(net.sf.hajdbc.state.distributed.NodeState.backup);
			old.updateToken(98); promoted.updateToken(98);
			// 模拟双写成功、两次健康线程进度通知均未到达 B。
			for (int i = 0; i < 2; i++) { old.incrementToken(); tick.invoke(old); }
			old.stop();
			when(right.getLocal()).thenReturn(b);
			when(right.getMembers()).thenReturn(Collections.singletonList(b));
			when(right.getDatabaseCluster().getLocalDatabase()).thenReturn(mock(net.sf.hajdbc.Database.class));
			promoted.host(b, 98);
			Assert.assertTrue(promoted.isHost());
			promoted.incrementToken(); tick.invoke(promoted);
		} finally { old.stop(); promoted.stop(); }
		ClusterHealthImpl first = new ClusterHealthImpl(left), second = new ClusterHealthImpl(right);
		String hosts = "jgroups.tcpping.initial_hosts", previous = System.getProperty(hosts);
		try {
			System.setProperty(hosts, ",");
			java.util.Map<Member, NodeHealth> replies = new java.util.LinkedHashMap<>();
			replies.put(a, first.getNodeHealth()); replies.put(b, second.getNodeHealth());
			Assert.assertEquals(100, replies.get(a).getLocal());
			Assert.assertEquals(99, replies.get(b).getLocal());
			when(left.getMembers()).thenReturn(java.util.Arrays.asList(a, b));
			when(left.executeAll(org.mockito.Matchers.any(NodeHealthCommand.class))).thenReturn(replies);
			Method elect = ClusterHealthImpl.class.getDeclaredMethod("doElect", long.class);
			elect.setAccessible(true);
			// 模拟已安装 H2 恢复运行时的两个成员。旧成员不报告活动状态。
			for (NodeHealth reply : replies.values()) reply.setLocalDatabaseActive(false);
			long begin = System.nanoTime() - TimeUnit.SECONDS.toNanos(12);
			Object elected = elect.invoke(first, begin);
			Assert.assertFalse("Cold restart selected the stale former host", replies.entrySet().iterator().next().equals(elected));
			Assert.assertNull(elected);
			Assert.assertTrue(replies.get(b).isLastOnlyHost());
			replies.put(a, replies.remove(a));
			Assert.assertNull(elect.invoke(first, begin));
			replies.get(b).setState(net.sf.hajdbc.state.distributed.NodeState.backup);
			Assert.assertEquals(b, ((java.util.Map.Entry) elect.invoke(first, begin)).getKey());
			replies.get(b).setState(net.sf.hajdbc.state.distributed.NodeState.offline);
			replies.get(b).setLastOnlyHost(false);
			Assert.assertEquals(a, ((java.util.Map.Entry) elect.invoke(first, begin)).getKey());
		} finally { restore(hosts, previous); first.stop(); second.stop(); }
	}

	@Test(timeout = 20000)
	public void blockedFileWorkersCannotResetOrAdvanceLocalProgress() throws Exception
	{
		LocalTokenStore local = new LocalTokenStore("busy.token");
		local.update(6901);
		local.setOnlyHost(true);
		CountDownLatch started = new CountDownLatch(2), release = new CountDownLatch(1);
		ExecutorService callers = Executors.newFixedThreadPool(2);
		try {
			for (int i = 0; i < 2; i++) {
				callers.submit(() -> TokenStore.timeoutUtil.call(() -> {
					started.countDown();
					return release.await(12, TimeUnit.SECONDS);
				}, false, 14, TimeUnit.SECONDS));
			}
			Assert.assertTrue(started.await(3, TimeUnit.SECONDS));
			Assert.assertNull(local.current());
			Assert.assertEquals(6901, local.getToken());
			Assert.assertFalse(local.advance(6902));
		} finally {
			release.countDown();
			callers.shutdown();
			Assert.assertTrue(callers.awaitTermination(3, TimeUnit.SECONDS));
		}
		Assert.assertEquals(6901, local.current().token);
		Assert.assertTrue(local.isOnlyHost());
		local.update(6902);
		local.update(6664);
		Assert.assertEquals(6902, new LocalTokenStore("busy.token").getToken());
	}

	@Test
	public void invalidLocalReadCannotProduceOrPublishTokenOne() throws Exception
	{
		DistributedStateManager manager = stateManager();
		when(manager.getDatabaseCluster().getNodeCount()).thenReturn(2);
		ClusterHealthImpl health = new ClusterHealthImpl(manager);
		try {
			Path local = PathHelper.helper.get("cluster-health-test.token");
			Path mounts = temporaryFolder.newFile("mounts").toPath();
			Path volume = temporaryFolder.newFolder("progress").toPath();
			System.setProperty(HaJdbcPaths.MOUNTS_FILE_PROPERTY, mounts.toString());
			Path shared = Files.createDirectory(volume.resolve(".sconf")).resolve(local.getFileName());
			Files.write(shared, java.util.Arrays.asList("6664", "0"));
			Files.write(local, java.util.Arrays.asList("6901", "1"));
			Assert.assertEquals(6901, health.getNodeHealth().getLocal());
			Files.write(local, Collections.singletonList("broken"));
			Assert.assertEquals(-1, health.getNodeHealth().getLocal());
			Assert.assertFalse(health.getNodeHealth().isLastOnlyHost());
			health.setState(net.sf.hajdbc.state.distributed.NodeState.host);
			Method tick = ClusterHealthImpl.class.getDeclaredMethod("updateNewToken");
			tick.setAccessible(true);
			health.incrementToken();
			tick.invoke(health);
			Assert.assertEquals("broken", Files.readAllLines(local).get(0));
			Files.write(local, java.util.Arrays.asList("6901", "1"));
			tick.invoke(health);
			Assert.assertEquals("6902", Files.readAllLines(local).get(0));
			Assert.assertEquals("6664", Files.readAllLines(shared).get(0));
			Files.write(mounts, Collections.singletonList("none " + volume + " LeoFS rw 0 0"));
			tick.invoke(health);
			Assert.assertEquals("6902", Files.readAllLines(shared).get(0));
		} finally { health.stop(); }
	}

	@Test
	public void startPropagatesStartupFailureInsteadOfExitingJvm()
	{
		DistributedStateManager stateManager = stateManager();
		ClusterHealthImpl health = new FailingClusterHealth(stateManager);

		try
		{
			health.start();
			Assert.fail("Expected startup failure to be propagated");
		}
		catch (IllegalStateException e)
		{
			Assert.assertEquals(StartFailException.MESSAGE, e.getMessage());
			Assert.assertTrue(e.getCause() instanceof StartFailException);
		}
		finally
		{
			health.stop();
		}
	}

	@Test
	public void stopShutsDownHealthExecutors() throws Exception
	{
		ClusterHealthImpl health = new ClusterHealthImpl(stateManager());

		health.stop();

		Assert.assertTrue(executorService(health, "scheduledService").isShutdown());
		Assert.assertTrue(executorService(health, "executorService").isShutdown());
	}

	@Test
	@SuppressWarnings("unchecked")
	public void missingHealthRepliesDoNotElectAndNextLegacyReplyStillWorks() throws Exception
	{
		DistributedStateManager manager = stateManager();
		Member member = new AddressMember(UUID.randomUUID());
		NodeHealth legacy = new NodeHealth();
		legacy.setState(NodeState.host);
		when(manager.getMembers()).thenReturn(Collections.singletonList(member));
		when(manager.executeAll(org.mockito.Matchers.any(NodeHealthCommand.class)))
			.thenReturn(null).thenReturn(Collections.singletonMap(member, legacy));
		ClusterHealthImpl health = new ClusterHealthImpl(manager);
		try {
			Method round = ClusterHealthImpl.class.getDeclaredMethod("doElect", long.class);
			round.setAccessible(true);
			Assert.assertNull(round.invoke(health, System.nanoTime()));
			verify(manager, never()).getMembers();
			java.util.Map.Entry<?, ?> selected = (java.util.Map.Entry<?, ?>) round.invoke(health, System.nanoTime());
			Assert.assertEquals(member, selected.getKey());
		} finally { health.stop(); }
	}

	@Test
	@SuppressWarnings("unchecked")
	public void stoppedElectionWaiterReleasesLockWithoutPollingClosedChannel() throws Exception
	{
		DistributedStateManager manager = stateManager();
		LockManager locks = mock(LockManager.class);
		java.util.concurrent.locks.Lock lock = mock(java.util.concurrent.locks.Lock.class);
		when(manager.getDatabaseCluster().getLockManager()).thenReturn(locks);
		when(locks.onlyLock(ClusterHealthImpl.HOST_ELECT)).thenReturn(lock);
		ClusterHealthImpl health = new ClusterHealthImpl(manager);
		org.mockito.Mockito.doAnswer(call -> {
			health.stop();
			return null;
		}).when(lock).lockInterruptibly();
		try {
			Method elect = ClusterHealthImpl.class.getDeclaredMethod("elect");
			elect.setAccessible(true);
			elect.invoke(health);
			verify(lock).unlock();
			verify(manager, never()).executeAll(org.mockito.Matchers.any(NodeHealthCommand.class));
		} finally { health.stop(); }
	}

	@Test
	@SuppressWarnings("unchecked")
	public void startupTimeoutDiscardsInFlightElectionAndReleasesLock() throws Exception
	{
		DistributedStateManager manager = stateManager();
		LockManager locks = mock(LockManager.class);
		java.util.concurrent.locks.Lock lock = mock(java.util.concurrent.locks.Lock.class);
		when(manager.getDatabaseCluster().getLockManager()).thenReturn(locks);
		when(locks.onlyLock(ClusterHealthImpl.HOST_ELECT)).thenReturn(lock);
		Member local = new AddressMember(UUID.randomUUID());
		when(manager.getLocal()).thenReturn(local);
		when(manager.getMembers()).thenReturn(Collections.singletonList(local));
		NodeHealth candidate = new NodeHealth();
		candidate.setState(NodeState.host);
		ClusterHealthImpl health = new ClusterHealthImpl(manager);
		// 启动超时关闭健康服务时，本轮请求已发出，通道仍可能返回有效的旧结果。
		when(manager.executeAll(org.mockito.Matchers.any(NodeHealthCommand.class))).thenAnswer(call -> {
			health.stop();
			return Collections.singletonMap(local, candidate);
		});
		try {
			Method elect = ClusterHealthImpl.class.getDeclaredMethod("elect");
			elect.setAccessible(true);
			elect.invoke(health);
			Assert.assertNull(health.getHost());
			Assert.assertEquals(NodeState.offline, health.getState());
			verify(lock).unlock();
			verify(manager, never()).getMembers();
			verify(manager).executeAll(org.mockito.Matchers.any(NodeHealthCommand.class));
		} finally { health.stop(); }
	}

	@Test
	@SuppressWarnings("unchecked")
	public void everyElectionCandidatePathRejectsIsolatedDatabaseWithoutRemovingItsVote() throws Exception
	{
		ClusterHealthImpl health = new ClusterHealthImpl(stateManager());
		try {
			Member isolated = new AddressMember(UUID.randomUUID()), healthy = new AddressMember(UUID.randomUUID());
			NodeHealth denied = new NodeHealth(), accepted = new NodeHealth();
			denied.setRecoveryEligible(false); denied.setLastOnlyHost(true);
			accepted.setRecoveryEligible(true); accepted.setLastOnlyHost(true);
			java.util.Map<Member, NodeHealth> all = new java.util.LinkedHashMap<>();
			all.put(isolated, denied); all.put(healthy, accepted);
			for (String path : new String[] {"findNodeByToken", "findNodeByEmpty", "findNodeByLastOnlyHost", "findNodeByValidLocal"}) {
				boolean empty = path.equals("findNodeByEmpty");
				denied.setLocal(empty ? 0 : 100); denied.setArbiter(empty ? 0 : 1);
				accepted.setLocal(empty ? 0 : 2); accepted.setArbiter(empty ? 0 : 1);
				Method method = ClusterHealthImpl.class.getDeclaredMethod(path, java.util.Map.class);
				method.setAccessible(true);
				java.util.Map.Entry<Member, NodeHealth> elected = (java.util.Map.Entry<Member, NodeHealth>) method.invoke(health, all);
				Assert.assertEquals(path, healthy, elected.getKey()); Assert.assertEquals(2, all.size());
			}
			for (net.sf.hajdbc.state.distributed.NodeState state : new net.sf.hajdbc.state.distributed.NodeState[] {
				net.sf.hajdbc.state.distributed.NodeState.host, net.sf.hajdbc.state.distributed.NodeState.backup }) {
				denied.setState(state); accepted.setState(state);
				Method method = ClusterHealthImpl.class.getDeclaredMethod("findNodeByState", java.util.Map.class, net.sf.hajdbc.state.distributed.NodeState.class);
				method.setAccessible(true);
				Assert.assertEquals(healthy, ((java.util.Map.Entry<Member, NodeHealth>) method.invoke(health, all, state)).getKey());
				Assert.assertEquals(2, all.size());
			}
			NodeHealth copied = net.sf.hajdbc.util.Objects.deserialize(net.sf.hajdbc.util.Objects.serialize(denied));
			Assert.assertFalse(copied.isRecoveryEligible());
			Assert.assertTrue("An old optional field keeps its old semantics", new NodeHealth().isRecoveryEligible());
		} finally { health.stop(); }
	}

	@Test
	public void legacyHealthQueryWaitsForRecoveryBeforeReportingReady() throws Exception
	{
		// 3.6.70 的序列化描述符为 UID 1、零字段。
		java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
		try (java.io.DataOutputStream out = new java.io.DataOutputStream(bytes)) {
			out.writeInt(0xaced0005);
			out.writeShort(0x7372);
			out.writeUTF(NodeHealthCommand.class.getName());
			out.writeLong(1L);
			out.writeByte(2);
			out.writeShort(0);
			out.writeShort(0x7870);
		}
		NodeHealthCommand legacy = net.sf.hajdbc.util.Objects.deserialize(bytes.toByteArray());
		NodeHealthCommand current = net.sf.hajdbc.util.Objects.deserialize(
				net.sf.hajdbc.util.Objects.serialize(new NodeHealthCommand()));
		DistributedStateManager context = mock(DistributedStateManager.class);
		ClusterHealth health = mock(ClusterHealth.class);
		when(context.getHealth()).thenReturn(health);
		for (boolean eligible : new boolean[] {false, true}) {
			for (net.sf.hajdbc.state.distributed.NodeState state : net.sf.hajdbc.state.distributed.NodeState.values()) {
				NodeHealth snapshot = new NodeHealth();
				snapshot.setState(state);
				snapshot.setRecoveryEligible(eligible);
				when(health.getNodeHealth()).thenReturn(snapshot);
				Assert.assertEquals(state, current.execute(context).getState());
				Assert.assertEquals(!eligible && state == net.sf.hajdbc.state.distributed.NodeState.ready
						? net.sf.hajdbc.state.distributed.NodeState.offline : state, legacy.execute(context).getState());
			}
		}
	}

	@Test
	public void healthWatchDogsUseConfiguredSystemFiles() throws Exception
	{
		File mounts = this.temporaryFolder.newFile("mounts");
		File managerFsIps = this.temporaryFolder.newFile("mfs_ip");
		System.setProperty(HaJdbcPaths.MOUNTS_FILE_PROPERTY, mounts.getAbsolutePath());
		System.setProperty(HaJdbcPaths.MANAGER_FS_IP_FILE_PROPERTY, managerFsIps.getAbsolutePath());

		ClusterHealthImpl health = new ClusterHealthImpl(stateManager());

		try
		{
			Assert.assertEquals(mounts.getAbsoluteFile(), fileWatchDogFile(health, "fileWatchDog"));
			Assert.assertEquals(managerFsIps.getAbsoluteFile(), fileWatchDogFile(health, "managerFsIpFileWatchDog"));
		}
		finally
		{
			health.stop();
		}
	}

	@Test
	public void localHealthChecksReuseResolutionAndInvalidateOnIpChange() throws Exception
	{
		DistributedStateManager stateManager = stateManager("127.0.0.1");
		CountingResolver resolver = new CountingResolver();
		CachedNetworkInterfaceResolver cache = new CachedNetworkInterfaceResolver(resolver, new SystemNanoTimeSource());
		ClusterHealthImpl health = new ClusterHealthImpl(stateManager, cache);

		try
		{
			Assert.assertTrue(invokeIsUp(health));
			Assert.assertTrue(invokeIsUp(health));
			Assert.assertEquals(1, resolver.calls);

			when(stateManager.getLocalIp()).thenReturn("127.0.0.2");
			Assert.assertTrue(invokeIsUp(health));
			when(stateManager.getLocalIp()).thenReturn("127.0.0.1");
			Assert.assertTrue(invokeIsUp(health));
			Assert.assertEquals(3, resolver.calls);
		}
		finally
		{
			health.stop();
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	public void remoteHostUsesDatabaseIpInsteadOfDatabaseId()
	{
		String localIp = "10.0.0.1";
		String hostIp = "10.0.0.2";
		Address localAddress = address(localIp, 1);
		Address hostAddress = address(hostIp, 2);
		Member local = new AddressMember(localAddress);
		Member host = new AddressMember(hostAddress);
		DistributedStateManager stateManager = stateManager(localIp);
		DatabaseCluster cluster = stateManager.getDatabaseCluster();
		Balancer balancer = mock(Balancer.class);
		Set<String> activeDatabases = Collections.unmodifiableSet(new HashSet<String>());
		net.sf.hajdbc.state.StateManager localState = mock(net.sf.hajdbc.state.StateManager.class);
		MockDatabase hostDatabase = new MockDatabase("db-host");
		hostDatabase.setIp(hostIp);

		when(stateManager.getLocal()).thenReturn(local);
		when(stateManager.getActiveDatabases()).thenReturn(activeDatabases);
		when(stateManager.getLocalStateManager()).thenReturn(localState);
		when(cluster.getDatabase(hostIp)).thenThrow(new IllegalArgumentException("database id is not ip"));
		when(cluster.getDatabaseByIp(hostIp)).thenReturn(hostDatabase);
		when(cluster.getBalancer()).thenReturn(balancer);
		when(balancer.size()).thenReturn(1);

		try
		{
			ClusterHealthImpl health = new ClusterHealthImpl(stateManager);
			health.host(host, 1L);

			Assert.assertTrue(activeDatabases.isEmpty());
			verify(cluster).activate(hostDatabase, localState);
			verify(cluster).getDatabaseByIp(hostIp);
			verify(cluster, never()).getDatabase(hostIp);
		}
		finally
		{
			UUID.remove(localAddress);
			UUID.remove(hostAddress);
		}
	}

	private static DistributedStateManager stateManager()
	{
		return stateManager("127.0.0.1");
	}

	private static DistributedStateManager stateManager(String localIp)
	{
		DistributedStateManager stateManager = mock(DistributedStateManager.class);
		DatabaseCluster cluster = mock(DatabaseCluster.class);
		when(stateManager.getDatabaseCluster()).thenReturn(cluster);
		when(stateManager.getLocalIp()).thenReturn(localIp);
		when(cluster.getId()).thenReturn("cluster-health-test");
		when(cluster.getNodes()).thenReturn(Collections.singletonList(localIp));
		return stateManager;
	}

	private static Address address(String ip, long seed)
	{
		Address address = new UUID(0, seed);
		UUID.add(address, ip);
		return address;
	}

	private static ExecutorService executorService(ClusterHealthImpl health, String fieldName) throws Exception
	{
		Field field = ClusterHealthImpl.class.getDeclaredField(fieldName);
		field.setAccessible(true);
		return (ExecutorService) field.get(health);
	}

	private static File fileWatchDogFile(ClusterHealthImpl health, String fieldName) throws Exception
	{
		Field field = ClusterHealthImpl.class.getDeclaredField(fieldName);
		field.setAccessible(true);
		FileWatchDog watchDog = (FileWatchDog) field.get(health);
		Field file = FileWatchDog.class.getDeclaredField("file");
		file.setAccessible(true);
		return ((File) file.get(watchDog)).getAbsoluteFile();
	}

	private static void restore(String property, String value)
	{
		if (value == null)
		{
			System.clearProperty(property);
		}
		else
		{
			System.setProperty(property, value);
		}
	}

	private static boolean invokeIsUp(ClusterHealthImpl health) throws Exception
	{
		Method method = ClusterHealthImpl.class.getDeclaredMethod("isUp");
		method.setAccessible(true);
		return (Boolean) method.invoke(health);
	}

	private static final class SystemNanoTimeSource implements CachedNetworkInterfaceResolver.NanoTimeSource
	{
		@Override
		public long nanoTime()
		{
			return System.nanoTime();
		}
	}

	private static final class CountingResolver implements CachedNetworkInterfaceResolver.SnapshotProvider
	{
		private final NetworkInterface networkInterface;
		private int calls;

		private CountingResolver() throws Exception
		{
			this.networkInterface = NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress());
			Assert.assertNotNull(this.networkInterface);
		}

		@Override
		public java.util.Collection<CachedNetworkInterfaceResolver.InterfaceAddresses> load()
		{
			++this.calls;
			return Collections.singletonList(new CachedNetworkInterfaceResolver.InterfaceAddresses(this.networkInterface, java.util.Arrays.asList("127.0.0.1", "127.0.0.2")));
		}
	}

	private static class FailingClusterHealth extends ClusterHealthImpl
	{
		FailingClusterHealth(DistributedStateManager stateManager)
		{
			super(stateManager);
		}

		@Override
		protected void runStartupTask() throws StartFailException
		{
			throw new StartFailException("test failure");
		}
	}
}
