/*
 * HA-JDBC: High-Availability JDBC
 * Copyright (C) 2012  Paul Ferraro
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package net.sf.hajdbc.sql;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

import net.sf.hajdbc.DatabaseCluster;
import net.sf.hajdbc.DatabaseClusterConfigurationFactory;
import net.sf.hajdbc.DatabaseClusterFactory;
import net.sf.hajdbc.MockDriver;
import net.sf.hajdbc.balancer.Balancer;
import net.sf.hajdbc.durability.Durability;
import net.sf.hajdbc.lock.LockManager;
import net.sf.hajdbc.tx.TransactionIdentifierFactory;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import static org.mockito.Mockito.*;

/**
 * @author Paul Ferraro
 */
public class DriverTest
{
	private DatabaseClusterConfigurationFactory<java.sql.Driver, DriverDatabase> configurationFactory = mock(DatabaseClusterConfigurationFactory.class);
	private DatabaseClusterFactory<java.sql.Driver, DriverDatabase> factory = mock(DatabaseClusterFactory.class);
	private Connection connection = mock(Connection.class);
	
	private java.sql.Driver mockDriver = new MockDriver(this.connection);

	@Before
	public void before() throws SQLException
	{
		DriverManager.setLogWriter(new java.io.PrintWriter(System.out));
		DriverManager.registerDriver(this.mockDriver);
		Driver.setFactory(this.factory);
	}
	
	@After
	public void after() throws SQLException
	{
		DriverManager.deregisterDriver(this.mockDriver);
		DriverManager.setLogWriter(null);
	}
	
	@Test
	public void acceptsURL()
	{
		Driver driver = new Driver();
		
		Assert.assertTrue(driver.acceptsURL("jdbc:ha-jdbc:cluster"));
		Assert.assertTrue(driver.acceptsURL("jdbc:ha-jdbc://cluster"));
		Assert.assertTrue(driver.acceptsURL("jdbc:ha-jdbc://cluster/database"));
		Assert.assertFalse(driver.acceptsURL("jdbc:postgresql:database"));
		Assert.assertFalse(driver.acceptsURL("jdbc:postgresql://server"));
		Assert.assertFalse(driver.acceptsURL("jdbc:postgresql://server/database"));
	}
	
	@Test
	@SuppressWarnings("unchecked")
	public void dynamicPairRegistrationRestoresLocalReconnectPolicy() throws Exception
	{
		net.sf.hajdbc.DatabaseClusterConfiguration<java.sql.Driver, DriverDatabase> config =
			mock(net.sf.hajdbc.DatabaseClusterConfiguration.class, RETURNS_DEEP_STUBS);
		java.util.concurrent.ConcurrentMap<String, DriverDatabase> databases = new java.util.concurrent.ConcurrentHashMap<>();
		DriverDatabase original = new DriverDatabase();
		original.setId("replica");
		original.setLocation("jdbc:h2:tcp://127.0.0.1/test;AUTO_RECONNECT=TRUE");
		databases.put("replica", original);
		databases.put("primary", new DriverDatabase());
		when(config.getDatabaseMap()).thenReturn(databases);
		when(config.getDialectFactory().createDialect()).thenReturn(new net.sf.hajdbc.dialect.h2.H2Dialect());
		// 只执行启动时的配置初始化，不启动通信通道。
		IllegalStateException stop = new IllegalStateException("configuration complete");
		when(config.getDurabilityFactory()).thenThrow(stop);
		DatabaseClusterImpl<java.sql.Driver, DriverDatabase> cluster = new DatabaseClusterImpl<>("pair", config, null);
		String root = System.getProperty("app.root");
		java.nio.file.Path temp = java.nio.file.Files.createTempDirectory("driver-pair");
		try {
			System.setProperty("app.root", temp.toString());
			try { cluster.start(); Assert.fail(); } catch (IllegalStateException expected) { Assert.assertSame(stop, expected); }
		} finally {
			if (root == null) System.clearProperty("app.root"); else System.setProperty("app.root", root);
			java.nio.file.Files.deleteIfExists(temp.resolve("pair.token"));
			java.nio.file.Files.delete(temp);
		}
		java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
		try (java.io.ObjectOutputStream out = new java.io.ObjectOutputStream(bytes)) { out.writeObject(original); }
		databases.remove("replica");
		try (java.io.ObjectInputStream in = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray()))) {
			cluster.addDatabase((DriverDatabase) in.readObject());
		}
		assertReconnectDisabled(databases.remove("replica"));
		DriverDatabase replacement = new DriverDatabase();
		replacement.setId("replica");
		when(config.getDatabaseFactory().createDatabase("replica")).thenReturn(replacement);
		cluster.add("replica");
		replacement.setLocation(original.getLocation());
		assertReconnectDisabled(databases.get("replica"));
	}

	private static void assertReconnectDisabled(DriverDatabase database) throws SQLException
	{
		java.sql.Driver physical = mock(java.sql.Driver.class);
		database.connect(physical, "");
		java.util.Properties expected = new java.util.Properties();
		expected.setProperty("AUTO_RECONNECT", "FALSE");
		expected.setProperty("AUTO_SERVER", "FALSE");
		verify(physical).connect("jdbc:h2:tcp://127.0.0.1/test", expected);
	}

	@Test
	public void protectedPairOverridesReconnectWithoutChangingConfiguration() throws Exception
	{
		Assert.assertEquals(2680421589104737832L, java.io.ObjectStreamClass.lookup(DriverDatabase.class).getSerialVersionUID());
		java.sql.Driver physical = mock(java.sql.Driver.class);
		DriverDatabase db = new DriverDatabase();
		java.util.Properties properties = new java.util.Properties();
		properties.setProperty("auto_Reconnect", "TRUE");
		properties.setProperty("AUTO_SERVER", "TRUE");
		properties.setProperty("user", "sa");
		for (String transport : new String[] {"tcp", "ssl"})
		{
			String base = "jdbc:h2:" + transport + "://127.0.0.1/test";
			String url = base + ";aUtO_ReConnect=TRUE;NETWORK_TIMEOUT=5000;AUTO_SERVER=TRUE";
			db.setLocation(url);
			db.setProtectedH2Pair(false);
			db.connectPhysical(physical, properties);
			verify(physical).connect(eq(url), same(properties));
			db.setProtectedH2Pair(true);
			db.connectPhysical(physical, properties);
			java.util.Properties expected = new java.util.Properties();
			expected.setProperty("AUTO_RECONNECT", "FALSE");
			expected.setProperty("AUTO_SERVER", "FALSE");
			expected.setProperty("user", "sa");
			verify(physical).connect(base + ";NETWORK_TIMEOUT=5000", expected);
			Assert.assertEquals(url, db.getLocation());
			Assert.assertEquals("TRUE", properties.getProperty("auto_Reconnect"));
			Assert.assertEquals("TRUE", properties.getProperty("AUTO_SERVER"));
		}
		db.setLocation("jdbc:mock:test");
		db.connectPhysical(physical, properties);
		verify(physical).connect(eq("jdbc:mock:test"), same(properties));
	}

	@Test
	public void connect() throws Exception
	{
		this.connect("jdbc:ha-jdbc:cluster1", "cluster1");
		this.connect("jdbc:ha-jdbc://cluster2", "cluster2");
		this.connect("jdbc:ha-jdbc://cluster3/dummy", "cluster3");
	}
	
	private void connect(String url, String id) throws Exception
	{
		DatabaseCluster<java.sql.Driver, DriverDatabase> cluster = mock(DatabaseCluster.class);
		Balancer<java.sql.Driver, DriverDatabase> balancer = mock(Balancer.class);
		LockManager lockManager = mock(LockManager.class);
		ExecutorService executor = Executors.newSingleThreadExecutor();
		
		final DriverDatabase database = new DriverDatabase();
		database.setId("db1");
		database.setLocation("jdbc:mock:test");
		
		Driver driver = new Driver();
		Driver.setConfigurationFactory(id, this.configurationFactory);

		when(this.factory.createDatabaseCluster(eq(id), same(this.configurationFactory))).thenReturn(cluster);
		
		when(cluster.isActive()).thenReturn(true);
		when(cluster.getBalancer()).thenReturn(balancer);
		when(cluster.getBalancer()).thenReturn(balancer);
		when(balancer.contains(database)).thenReturn(true);
		when(balancer.isEmpty()).thenReturn(false);
		when(balancer.size()).thenReturn(1);
		when(balancer.iterator()).thenAnswer(new Answer<Iterator<DriverDatabase>>()
		{
			@Override
			public Iterator<DriverDatabase> answer(InvocationOnMock invocation)
			{
				return Collections.singleton(database).iterator();
			}
		});
		when(balancer.next()).thenReturn(database);
		when(cluster.getExecutor()).thenReturn(executor);
		when(cluster.getLockManager()).thenReturn(lockManager);
		when(lockManager.readLock(null)).thenReturn(mock(Lock.class));
		when(cluster.getDurability()).thenReturn(mock(Durability.class));
		when(cluster.getTransactionIdentifierFactory()).thenReturn(mock(TransactionIdentifierFactory.class));
		
		try
		{
			Connection result = driver.connect(url, null);
			
			Assert.assertTrue(result.getClass().getName(), Proxy.isProxyClass(result.getClass()));
			ConnectionInvocationHandler<java.sql.Driver, DriverDatabase, java.sql.Driver> handler = (ConnectionInvocationHandler<java.sql.Driver, DriverDatabase, java.sql.Driver>) Proxy.getInvocationHandler(result);
			Assert.assertSame(this.connection, handler.getProxyFactory().get(database));
		}
		finally
		{
			try
			{
				Driver.stop(id);
			}
			finally
			{
				executor.shutdownNow();
				Assert.assertTrue("Executor did not terminate for cluster " + id, executor.awaitTermination(5, TimeUnit.SECONDS));
			}
		}
	}
}
