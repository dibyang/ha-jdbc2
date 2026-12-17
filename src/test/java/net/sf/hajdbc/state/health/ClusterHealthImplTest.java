package net.sf.hajdbc.state.health;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;

import net.sf.hajdbc.DatabaseCluster;
import net.sf.hajdbc.MockDatabase;
import net.sf.hajdbc.balancer.Balancer;
import net.sf.hajdbc.distributed.Member;
import net.sf.hajdbc.distributed.jgroups.AddressMember;
import net.sf.hajdbc.exception.StartFailException;
import net.sf.hajdbc.state.distributed.DistributedStateManager;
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
