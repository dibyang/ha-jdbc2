package net.sf.hajdbc.sql;

import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import net.sf.hajdbc.DatabaseClusterFactory;
import net.sf.hajdbc.dialect.h2.H2DialectFactory;
import net.sf.hajdbc.state.health.ClusterHealth;
import net.sf.hajdbc.distributed.Member;
import net.sf.hajdbc.state.distributed.DistributedManager;
import net.sf.hajdbc.state.simple.SimpleStateManagerFactory;
import net.sf.hajdbc.util.concurrent.cron.CronExpression;
import org.apache.commons.dbcp2.BasicDataSource;
import org.apache.commons.dbcp2.ConnectionFactory;
import org.h2.tools.Server;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** Isolated driver + DBCP lab. No production credentials, external DB, or service discovery. */
@SuppressWarnings({"unchecked", "rawtypes", "deprecation"})
public class H2DbcpLab implements AutoCloseable {
    static final boolean BASELINE=Boolean.getBoolean("lab.baseline");
    final String id = "lab" + UUID.randomUUID().toString().replace("-", "");
    final Server[] servers = new Server[2];
    final Connection[] admin = new Connection[2];
    final DriverDatabase[] db = new DriverDatabase[2];
    final List<Connection> logical = new ArrayList<>();
    int breakFresh = -1;
    Connection[] fresh;
    Connection freshLogical;
    final BasicDataSource pool = new BasicDataSource() {
        @Override protected ConnectionFactory createConnectionFactory() throws SQLException {
            ConnectionFactory base = super.createConnectionFactory();
            return () -> {
                Connection connection = base.createConnection();
                logical.add(connection);
                if (breakFresh>=0) {
                    freshLogical=connection;
                    fresh=physical();
                    fresh[breakFresh].close();
                    breakFresh=-1;
                }
                return connection;
            };
        }
    };
    final ClusterHealth health = mock(ClusterHealth.class);
    DatabaseClusterImpl<java.sql.Driver,DriverDatabase> cluster;
    volatile boolean running;
    final List<String> removals = new CopyOnWriteArrayList<>();
    final List<String> probes = new CopyOnWriteArrayList<>();
    volatile long stopped, removed, probeStart, probeEnd;
    volatile boolean host = true;
    boolean simulateElection;
    boolean staleRole;
    boolean missingReply;
    int notifications;
    boolean observeIsolation;
    boolean failAfterConnectionClose;
    SQLException[] bothConnectionErrors;
    boolean failBeforeConnectionClose;
    enum Fault { CLOSE, ABORT, STOP }
    Fault onRead;
    final PreparedStatement[] validation=new PreparedStatement[2];
    volatile int breakIsolation=-1;
    final List<String> reads=new CopyOnWriteArrayList<>();

    // 仅供独立缓存语句实验观察原始驱动结果，默认实验不改变任何调用。
    PreparedStatement watchValidation(int index, PreparedStatement statement) { return statement; }
    void configureLab(DriverDatabaseClusterConfiguration cfg) throws Exception {}
    void beforeRemoval(DriverDatabase target) {}

    // Only the isolation and statement controls use this forwarding observer.
    <T> T observe(Class<T> api, T actual, int index) {
        return api.cast(Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{api},
                (proxy,method,args) -> {
                    if (failBeforeConnectionClose && index==0 && api==Connection.class && method.getName().equals("close")) {
                        failBeforeConnectionClose=false;
                        throw new SQLException("injected before physical connection close","90007",90007);
                    }
                    if ("getTransactionIsolation".equals(method.getName())) {
                        reads.add("isolation"+index);
                        if (index==breakIsolation) {
                            breakIsolation=-1;
                            switch (onRead) {
                                case STOP: servers[index].stop(); break;
                                case ABORT: abort(index,sessionId(index)); break;
                                case CLOSE: ((Connection)actual).close(); break;
                            }
                        }
                    }
                    try {
                        Object result=method.invoke(actual,args);
                        if (bothConnectionErrors!=null && api==Connection.class && method.getName().equals("close"))
                            throw bothConnectionErrors[index];
                        if (failAfterConnectionClose && index==0 && api==Connection.class && method.getName().equals("close")) {
                            failAfterConnectionClose=false;
                            throw new SQLException("injected after physical connection close","90007",90007);
                        }
                        if (api==java.sql.Driver.class && result instanceof Connection)
                            return observe(Connection.class,(Connection)result,index);
                        if (result instanceof PreparedStatement && "prepareStatement".equals(method.getName())
                                && "SELECT 1".equals(args[0])) {
                            validation[index]=(PreparedStatement)result;
                            return watchValidation(index,validation[index]);
                        }
                        return result;
                    } catch (java.lang.reflect.InvocationTargetException ex) {
                        if ("getTransactionIsolation".equals(method.getName()) && ex.getCause() instanceof SQLException)
                            reads.add(index+"="+error((SQLException)ex.getCause()));
                        throw ex.getCause();
                    }
                }));
    }

    String databaseId(int index) { return index==0 ? "a" : "b"; }
    void start(boolean cron) throws Exception {
        for (int i=0; i<2; i++) {
            servers[i] = Server.createTcpServer("-tcpPort","0","-ifNotExists").start();
            String url = "jdbc:h2:tcp://127.0.0.1:" + servers[i].getPort() + "/mem:" + id + i;
            admin[i] = DriverManager.getConnection(url,"sa","");
            try (Statement s = admin[i].createStatement()) {
                s.execute("CREATE TABLE LAB (ID INT PRIMARY KEY)");
            }
            final int index=i;
            db[i] = !observeIsolation ? new DriverDatabase() : new DriverDatabase() {
                @Override public java.sql.Driver getConnectionSource() {
                    return observe(java.sql.Driver.class,super.getConnectionSource(),index);
                }
            };
            db[i].setId(databaseId(i));
            db[i].setLocation(url);
            db[i].setUser("sa");
            db[i].setLocal(i==0);
        }
        DriverDatabaseClusterConfiguration cfg = new DriverDatabaseClusterConfiguration();
        cfg.setDatabases(Arrays.asList(db));
        cfg.setStateManagerFactory(new SimpleStateManagerFactory());
        cfg.setDialectFactory(new H2DialectFactory());
        cfg.setMBeanRegistrar(null);
        configureLab(cfg);
        if (cron) cfg.setFailureDetectionExpression(new CronExpression("*/10 * * * * ?"));
        when(health.isHost()).thenAnswer(call -> host);
        DistributedManager<java.sql.Driver,DriverDatabase> members = mock(DistributedManager.class);
        Member local = mock(Member.class), peer = mock(Member.class);
        when(members.getLocal()).thenReturn(local);
        when(members.execute(any(net.sf.hajdbc.state.distributed.DeactivationCommand.class),eq(peer))).thenAnswer(call -> {
            notifications++;
            return missingReply ? null : Boolean.TRUE;
        });
        when(members.getMember(any())).thenReturn(peer);
        when(health.getHost()).thenAnswer(call -> host && !staleRole ? local : peer);
        cluster = new DatabaseClusterImpl<java.sql.Driver,DriverDatabase>(id,cfg,null) {
            @Override public DistributedManager<java.sql.Driver,DriverDatabase> getDistributedManager() {
                return running && simulateElection ? members : super.getDistributedManager();
            }
            @Override public DriverDatabase getLocalDatabase() { return db[0]; }
            @Override public ClusterHealth getClusterHealth() { return running ? health : null; }
            @Override boolean deactivate(DriverDatabase target, net.sf.hajdbc.state.StateManager state, java.util.Set<?> expected) {
                beforeRemoval(target);
                boolean changed = super.deactivate(target,state,expected);
                if (changed) {
                    removed = System.nanoTime();
                    String path = "";
                    for (StackTraceElement frame:Thread.currentThread().getStackTrace()) {
                        String cls = frame.getClassName();
                        if (cls.contains("InvokeOn") || cls.contains("H2ValidationStrategy") || cls.contains("FailureDetectionTask")
                                || cls.startsWith("org.apache.commons.dbcp2.PoolableConnection")) {
                            path += cls.substring(cls.lastIndexOf('.')+1)+"."+frame.getMethodName()+"/";
                        }
                    }
                    removals.add(target.getId()+":"+path);
                }
                return changed;
            }
            @Override public boolean isAlive(DriverDatabase target, net.sf.hajdbc.logging.Level level) {
                if (target==db[1]) probeStart=System.nanoTime();
                boolean ok=super.isAlive(target,level);
                if (target==db[1]) probeEnd=System.nanoTime();
                if (running) probes.add(target.getId()+"="+ok);
                return ok;
            }
        };
        DatabaseClusterFactory factory = mock(DatabaseClusterFactory.class);
        when(factory.createDatabaseCluster(eq(id),any())).thenReturn(cluster);
        Driver.setFactory(factory);
        Driver.setConfigurationFactory(id, mock(net.sf.hajdbc.DatabaseClusterConfigurationFactory.class));
        pool.setDriverClassName(Driver.class.getName());
        pool.setUrl("jdbc:ha-jdbc:" + id);
        pool.setUsername("sa");
        pool.setPassword("");
        pool.setMaxTotal(1);
        pool.setMaxWaitMillis(3000);
        pool.setValidationQuery("SELECT 1");
        pool.setValidationQueryTimeout(100000);
        pool.setDefaultQueryTimeout(6);
        pool.setTestOnBorrow(true);
        pool.setTestOnReturn(true);
        pool.setTestWhileIdle(false);
        try (Connection c = pool.getConnection()) {
            assertTrue(c.getAutoCommit());
            assertEquals(2,cluster.getBalancer().size());
        }
        running = true;
        assertEquals(1,pool.getNumIdle());
    }

    Connection last() { return logical.get(logical.size()-1); }
    Connection[] physical() {
        ConnectionInvocationHandler handler = (ConnectionInvocationHandler)Proxy.getInvocationHandler(last());
        Connection[] pair = new Connection[2];
        for(Object o : handler.getProxyFactory().entries()) {
            Map.Entry entry = (Map.Entry)o;
            pair[entry.getKey()==db[0] ? 0 : 1] = (Connection) entry.getValue();
        }
        assertNotNull(pair[0]);
        assertNotNull(pair[1]);
        return pair;
    }
    static int query(Connection c,String sql) throws SQLException {
        try(Statement s=c.createStatement();ResultSet rs=s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }
    static void insert(Connection c,int key) throws SQLException {
        try(PreparedStatement s=c.prepareStatement("INSERT INTO LAB(ID) VALUES(?)")) {
            s.setInt(1,key);
            assertEquals(1,s.executeUpdate());
        }
    }
    String rows() throws SQLException {
        return query(admin[0],"SELECT COUNT(*) FROM LAB")+":"+query(admin[1],"SELECT COUNT(*) FROM LAB");
    }
    void checkBothReachable() throws SQLException {
        int size=cluster.getBalancer().size();
        for(int i=0;i<2;i++) {
            try(Connection independent=DriverManager.getConnection(db[i].getLocation(),"sa","")) {
                assertEquals(query(admin[i],"SELECT COUNT(*) FROM LAB"),
                        query(independent,"SELECT COUNT(*) FROM LAB"));
            }
        }
        assertEquals(size,cluster.getBalancer().size());
    }
    static String error(SQLException ex) {
        return ex.getSQLState()+"/"+ex.getErrorCode();
    }
    static String closed(Connection[] pair) throws SQLException {
        return (pair[0].isClosed()?"C":"O")+(pair[1].isClosed()?"C":"O");
    }
    int sessions(int i) throws SQLException {
        return query(admin[i],"SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_ID<>SESSION_ID()");
    }
    int sessionId(int index) throws SQLException {
        assertEquals(1,sessions(index));
        return query(admin[index],"SELECT SESSION_ID FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_ID<>SESSION_ID()");
    }
    void abort(int index,int session) throws SQLException {
        assertEquals(1,query(admin[index],"SELECT CASE WHEN ABORT_SESSION("+session+") THEN 1 ELSE 0 END"));
    }
    void awaitEmpty() throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while (sessions(0)+sessions(1)>0 && System.nanoTime()<until) Thread.sleep(20);
        assertEquals(0,sessions(0)+sessions(1));
    }
    void exercise(String phase,int index,boolean abort) throws Exception {
        start(false);
        Connection old=last();
        Connection[] pair=physical();
        assertEquals("OO",closed(pair));
        Connection active=phase.equals("idle") ? null : pool.getConnection();
        assertSame(old,last());
        if (phase.equals("committed")) {
            insert(active,1);
            assertEquals("1:1",rows());
        }
        if (phase.equals("pending")) {
            active.setAutoCommit(false);
            insert(active,1);
            assertEquals("0:0",rows());
            for(Connection c:pair) assertEquals(1,query(c,"SELECT COUNT(*) FROM LAB"));
            ConnectionProxyFactory factory=(ConnectionProxyFactory)((ConnectionInvocationHandler)
                    Proxy.getInvocationHandler(old)).getProxyFactory();
            LocalTransactionContext tx=(LocalTransactionContext)factory.getTransactionContext();
            assertNull(tx.transactionId);
        }
        int[] original={sessionId(0),sessionId(1)};
        if (abort) abort(index,original[index]);
        else pair[index].close();
        String injected=closed(pair);
        String outcome="ok";
        if(active!=null) {
            try { active.close(); } catch(SQLException ex) {outcome=error(ex);}
        }
        String returned=pool.getNumIdle()+"/"+closed(pair);
        boolean deactivated=abort || (BASELINE && index==1);
        boolean reuse=BASELINE && deactivated;
        if (active!=null) {
            assertTrue(active.isClosed());
            assertEquals(reuse?1:0,pool.getNumIdle());
            if (!reuse) {
                assertEquals("CC",closed(pair));
                awaitEmpty();
            }
        }
        String next="none";
        int routesAtBorrow=-1;
        try(Connection c=pool.getConnection()) {
            next=last()==old?"same":"new";
            routesAtBorrow=cluster.getBalancer().size();
            if (!phase.equals("pending") && routesAtBorrow==2 && next.equals("new")) {
                insert(c,2);
                next+="/write";
            }
        } catch(SQLException ex) {next+="/"+error(ex);}
        String before=closed(pair);
        int remaining=0;
        for(int i=0;i<2;i++) remaining+=query(admin[i],
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_ID="+original[i]);
        assertEquals(0,pool.getNumActive());
        assertEquals(1,pool.getNumIdle());
        assertTrue("unexpected borrow "+next,next.equals("new") || next.equals("new/write") || next.equals("same"));
        assertEquals(deactivated ? 1 : 2,routesAtBorrow);
        assertEquals(deactivated ? 1 : 0,removals.size());
        assertEquals(!deactivated,cluster.getBalancer().contains(db[index]));
        assertTrue(cluster.getBalancer().contains(db[1-index]));
        assertEquals(reuse,next.equals("same"));
        if (!reuse) {
            assertEquals("CC",before);
            assertEquals(0,remaining);
        } else {
            // Characterize the old implementation. Never perform a write through this handle.
            assertEquals(1,routesAtBorrow);
            assertEquals(1,remaining);
        }
        int expected=(phase.equals("committed")?1:0)+(next.endsWith("/write")?1:0);
        assertEquals(expected+":"+expected,rows());
        checkBothReachable();
        if (phase.equals("pending")) {
            // 同一主键须能从独立会话立即重用，不能仅凭外部读不到未提交行认定已经回滚。
            for (Connection a:admin) {
                a.setAutoCommit(false);
                try {
                    insert(a,1);
                } finally {
                    a.rollback();
                    a.setAutoCommit(true);
                }
            }
        }
        String evidence="phase="+phase+" fault="+(abort?"abort":"close")+index+" return="+outcome+
                " pre="+injected+" idle/old="+returned+" borrow="+next+" oldAfter="+before+" liveOld="+remaining+" routes="+routesAtBorrow+
                " rows="+rows()+" removed="+removals;
        pool.close();
        System.out.println("LAB "+evidence+" poolClose="+closed(pair)+" sessions="+sessions(0)+":"+sessions(1));
        if(phase.equals("pending")) assertEquals("0:0",rows());
        awaitEmpty();
    }
    void newConnection(int index) throws Exception {
        start(false);
        pool.invalidateConnection(pool.getConnection());
        awaitEmpty();
        breakFresh=index;
        String outcome;
        try (Connection c=pool.getConnection()) {
            outcome=last()==freshLogical?"same":"replaced";
        } catch (SQLException ex) { outcome=error(ex); }
        assertNotNull(fresh);
        if (!BASELINE || index==0) {
            assertFalse(outcome.equals("same"));
            assertEquals("CC",closed(fresh));
            assertEquals(0,pool.getNumIdle());
            awaitEmpty();
        } else assertEquals("same",outcome);
        assertEquals(BASELINE && index==1 ? 1 : 2,cluster.getBalancer().size());
        checkBothReachable();
        System.out.println("LAB fresh="+index+" borrow="+outcome+" idle="+pool.getNumIdle()+
                " oldAfter="+closed(fresh)+" routes="+cluster.getBalancer().size()+" removed="+removals);
        pool.close();
        awaitEmpty();
    }
    void statementOnly() throws Exception {
        observeIsolation=true;
        start(false);
        Connection old=last();
        Connection[] pair=physical();
        assertFalse(validation[1].isClosed());
        validation[1].close();
        assertEquals("OO",closed(pair));
        try(Connection c=pool.getConnection()) {
            assertEquals(BASELINE,last()==old);
            assertEquals(BASELINE ? 1 : 2,cluster.getBalancer().size());
            if (!BASELINE) assertEquals("CC",closed(pair));
            System.out.println("LAB statementOnly pre=OO same="+(last()==old)+" oldAfter="+closed(pair)+
                    " routes="+cluster.getBalancer().size()+" removed="+removals);
        }
        checkBothReachable();
        pool.close();
        awaitEmpty();
    }
    void isolation(int index,Fault fault) throws Exception {
        observeIsolation=true;
        onRead=fault;
        start(false);
        Connection c=pool.getConnection();
        Connection old=last();
        Connection[] pair=physical();
        reads.clear();
        breakIsolation=index;
        c.close();
        boolean hit=breakIsolation<0;
        breakIsolation=-1;
        String observed=reads.toString();
        assertEquals(index==0,hit);
        if(hit) {
            assertTrue(validation[0].isClosed());
            assertTrue(validation[1].isClosed());
            assertEquals("CC",closed(pair));
            assertEquals(0,pool.getNumIdle());
        }
        assertEquals(fault==Fault.CLOSE?2:1,cluster.getBalancer().size());
        if(fault!=Fault.STOP) checkBothReachable();
        try(Connection next=pool.getConnection()) {
            assertEquals(!hit,old==last());
            System.out.println("LAB isolation="+index+" fault="+fault+" reads="+observed+" hit="+hit+
                    " same="+(old==last())+" oldAfter="+closed(pair)+" routes="+cluster.getBalancer().size()+
                    " removed="+removals);
        }
        assertTrue(observed.contains("isolation0"));
        pool.close();
        if (fault==Fault.STOP && hit) await(() -> {
            try { return sessions(1-index)==0; }
            catch(SQLException ex) { throw new AssertionError(ex); }
        },2);
        else awaitEmpty();
    }
    void lockTimeout() throws Exception {
        start(false);
        try(Connection c=pool.getConnection()) {
            insert(c,1);
            c.setAutoCommit(false);
            for(Connection p:physical()) try(Statement s=p.createStatement()) {
                s.execute("SET LOCK_TIMEOUT 250");
            }
            for(Connection a:admin) {
                a.setAutoCommit(false);
                try(Statement s=a.createStatement()) {
                    assertEquals(1,s.executeUpdate("UPDATE LAB SET ID=3 WHERE ID=1"));
                }
            }
            try(PreparedStatement s=c.prepareStatement("UPDATE LAB SET ID=2 WHERE ID=1")) {
                s.executeUpdate();
                fail("locked update reported success");
            } catch(SQLException ex) {
                System.out.println("LAB locked update="+error(ex)+" routes="+cluster.getBalancer().size());
                assertEquals(50200,ex.getErrorCode());
            } finally {
                for(Connection a:admin) a.rollback();
                c.rollback();
            }
        }
        for(Connection a:admin) assertEquals(1,query(a,"SELECT ID FROM LAB"));
        assertEquals("1:1",rows());
        assertEquals(2,cluster.getBalancer().size());
        pool.close();
        awaitEmpty();
    }
    void skippedChecks() throws Exception {
        start(false);
        host=false;
        servers[1].stop();
        cluster.new FailureDetectionTask().run();
        assertTrue(probes.isEmpty());
        assertEquals(2,cluster.getBalancer().size());
        host=true;
        servers[0].stop();
        cluster.new FailureDetectionTask().run();
        assertTrue(probes.contains("a=false") && probes.contains("b=false"));
        assertEquals(2,cluster.getBalancer().size());
        System.out.println("LAB skipped nonhost=0 bothDown="+probes+" routes="+cluster.getBalancer().size());
    }
    static void await(java.util.function.BooleanSupplier condition,int seconds) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean() && System.nanoTime()<end) Thread.sleep(10);
        assertTrue("timeout waiting for probe or removal",condition.getAsBoolean());
    }
    long ms(long t) { return TimeUnit.NANOSECONDS.toMillis(t-stopped); }
    void stopDatabase(boolean cron) throws Exception {
        start(cron);
        Connection old=last();
        Connection[] pair=physical();
        if (cron) await(() -> probes.contains("b=true"),16);
        probes.clear();
        stopped=System.nanoTime();
        servers[1].stop();
        long down=System.nanoTime();
        if (!cron) {
            try(Connection ignored=pool.getConnection()) {
                assertEquals(BASELINE,old==last());
                if (!BASELINE) assertEquals("CC",closed(pair));
                System.out.println("LAB stop borrow returned");
            }
            assertTrue(probes.isEmpty());
            assertTrue(removals.get(0).contains(BASELINE?"InvokeOnManyInvocationStrategy":"H2ValidationStrategy"));
        } else {
            Thread.sleep(500);
            assertEquals(2,cluster.getBalancer().size());
        }
        await(() -> !removals.isEmpty(),18);
        assertEquals(1,cluster.getBalancer().size());
        assertTrue(cluster.getBalancer().contains(db[0]));
        System.out.println("LAB stop cron="+cron+" downMs="+ms(down)+" probeStartMs="+
                (cron?ms(probeStart):"-")+" probeEndMs="+(cron?ms(probeEnd):"-")+
                " removedMs="+ms(removed)+" probes="+probes+" path="+removals);
        if (cron) {
            assertTrue(probes.contains("b=false"));
            assertTrue(removals.get(0).contains("FailureDetectionTask"));
        }
    }
    // 保留借出连接持有的物理语句，分别模拟仅驱逐会话、驱逐后 TCP 同时断开。
    private void oldWriteAfterRestore(boolean breakTcp, boolean expectReconnect) throws Exception {
        simulateElection = true;
        // 本夹具不启动 JGroups，模拟双机分布式启动时设置的物理连接保护。
        for (DriverDatabase database : db) database.setProtectedH2Pair(!BASELINE);
        // 启动时用于初始化的连接归还后销毁，下一次借用使用双机成员视图。
        pool.setMaxIdle(0);
        try (Connection warm = pool.getConnection()) { assertTrue(warm.getAutoCommit()); }
        pool.setMaxIdle(1);
        int port = servers[1].getPort();
        Connection previous;
        try (Connection keeper = DriverManager.getConnection("jdbc:h2:mem:" + id + "1", "sa", "");
             Statement gate = keeper.createStatement();
             Connection loan = pool.getConnection();
             PreparedStatement stale = physical()[1].prepareStatement("INSERT INTO LAB VALUES(100)")) {
            previous = last();
            admin[1].close();
            gate.execute("SET EXCLUSIVE 1");
            gate.execute("SET EXCLUSIVE 2");
            gate.execute("DROP ALL OBJECTS");
            gate.execute("CREATE TABLE LAB(ID INT PRIMARY KEY)");
            gate.execute("SET EXCLUSIVE 0");
            if (breakTcp) {
                servers[1].stop();
                servers[1] = Server.createTcpServer("-tcpPort", String.valueOf(port), "-ifNotExists").start();
            }
            boolean written = false;
            try { written = stale.executeUpdate() == 1; }
            catch (SQLException failure) { System.out.println("LAB stale write rejected " + failure.getErrorCode()); }
            assertEquals(expectReconnect, written);
            assertEquals(expectReconnect ? 1 : 0, query(keeper, "SELECT COUNT(*) FROM LAB"));
            admin[1] = DriverManager.getConnection(db[1].getLocation(), "sa", "");
        }
        assertEquals(0, pool.getNumActive());
        if (!expectReconnect) {
            try (Connection next = pool.getConnection()) {
                assertNotSame("pool returned stale logical connection", previous, last());
                assertEquals(0, query(next, "SELECT COUNT(*) FROM LAB"));
            }
            assertEquals(0, pool.getNumActive());
            assertEquals("0:0", rows());
        }
        System.out.println("LAB reconnect tcpBreak=" + breakTcp + " staleWrite=" + expectReconnect
            + " rows=" + rows() + " active=" + pool.getNumActive());
    }

    @Override public void close() throws Exception {
        try { pool.close(); }
        finally {
            try { Driver.stop(id); }
            finally {
                for(Connection c: admin) if(c!=null) try { c.close(); } catch(SQLException ignored) {}
                for(Server server: servers) if(server!=null) server.stop();
            }
        }
    }
    public static void main(String[] args) throws Exception {
        System.out.println("LAB baselineExpectations="+BASELINE);
        if (Boolean.getBoolean("lab.reconnect")) {
            for (boolean tcp : new boolean[]{false, true}) try (H2DbcpLab lab = new H2DbcpLab() {
                @Override void configureLab(DriverDatabaseClusterConfiguration cfg) {
                    db[1].setLocation(db[1].getLocation() + ";AUTO_RECONNECT=TRUE");
                }
            }) {
                lab.start(false);
                lab.oldWriteAfterRestore(tcp, BASELINE && tcp);
            }
            return;
        }
        for(Class<?> type:new Class<?>[]{BasicDataSource.class,org.apache.commons.pool2.ObjectPool.class,
                Server.class,Driver.class}) System.out.println("LAB class "+type.getProtectionDomain().getCodeSource().getLocation());
        try(H2DbcpLab lab=new H2DbcpLab()) {
            lab.start(false);
            lab.physical();
            try(Connection c=lab.pool.getConnection()) {insert(c,1);}
            assertEquals("1:1",lab.rows());
            System.out.println("LAB baseline ok");
        }
        for(boolean abort:new boolean[]{false,true})
            for(String phase:new String[]{"idle","return","committed","pending"})
                for(int index=0;index<2;index++) try(H2DbcpLab lab=new H2DbcpLab()) {
                    lab.exercise(phase,index,abort);
                }
        for (int i=0;i<2;i++) {
            try(H2DbcpLab lab=new H2DbcpLab()) { lab.newConnection(i); }
            try(H2DbcpLab lab=new H2DbcpLab()) { lab.isolation(i,Fault.CLOSE); }
        }
        try(H2DbcpLab lab=new H2DbcpLab()) { lab.isolation(0,Fault.ABORT); }
        try(H2DbcpLab lab=new H2DbcpLab()) { lab.isolation(0,Fault.STOP); }
        try(H2DbcpLab lab=new H2DbcpLab()) { lab.statementOnly(); }
        try(H2DbcpLab lab=new H2DbcpLab()) { lab.lockTimeout(); }
        try(H2DbcpLab lab=new H2DbcpLab()) { lab.skippedChecks(); }
        for (boolean cron:new boolean[]{false,true}) try(H2DbcpLab lab=new H2DbcpLab()) {
            lab.stopDatabase(cron);
        }
    }
}
