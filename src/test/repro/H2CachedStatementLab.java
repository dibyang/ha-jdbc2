package net.sf.hajdbc.sql;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;
import static org.junit.Assert.*;

/** 只记录真实驱动返回值，不干预摘库。交换故障端验证路由方向及池中旧连接的淘汰。 */
public final class H2CachedStatementLab extends H2DbcpLab {
    enum Phase { BORROW, RETURN, COMMITTED, PENDING }
    enum Scenario { STATEMENT, SESSION, DOWN, OTHER_DOWN, PLAIN_DOWN }
    private final int[] codes = {-1, -1};
    private PreparedStatement[] cached;
    private Connection[] pair;
    private Phase phase;
    private Scenario scenario;
    private int target;
    private boolean armed;
    private String before;
    private long firstError;
    private String faultAt;
    private int hit = -1;
    private int originalQueries;
    private boolean failAfterStatementClose;
    private SQLException statementCloseError;
    private SQLException[] bothStatementErrors;

    // 只在负向用例中精确关闭真实对象或中止 H2 会话，异常由驱动产生。
    private Object observeRead(int index, java.lang.reflect.Method method, Object jdbc, Object[] args) throws Throwable {
        String name=method.getName();
        if ("executeQuery".equals(name) && jdbc==cached[index]) originalQueries++;
        if (hit<0 && (name.equals(faultAt) || ("abortExecute".equals(faultAt) && name.equals("executeQuery")))) {
            hit=index;
            if ("abortExecute".equals(faultAt)) abort(index,sessionId(index));
            else ((AutoCloseable)jdbc).close();
        }
        try {
            Object result=method.invoke(jdbc,args);
            if (result instanceof java.sql.ResultSet && "next".equals(faultAt)) {
                return Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{java.sql.ResultSet.class},
                        (rs,m,a) -> observeRead(index,m,result,a));
            }
            return result;
        } catch (InvocationTargetException ex) {
            if (index==hit && ex.getCause() instanceof SQLException) codes[index]=((SQLException)ex.getCause()).getErrorCode();
            throw ex.getCause();
        }
    }

    /** 只转发 H2 的真实结果。0 为成功，-1 为未调用。 */
    @Override PreparedStatement watchValidation(int index, PreparedStatement actual) {
        return (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PreparedStatement.class}, (proxy,method,args) -> {
            if (armed && faultAt!=null && !method.getName().equals("close")) return observeRead(index,method,actual,args);
            boolean measure=armed && cached[index]==actual && method.getName().equals("setQueryTimeout");
            try {
                Object result=method.invoke(actual,args);
                if (bothStatementErrors!=null && method.getName().equals("close"))
                    throw bothStatementErrors[index];
                if (failAfterStatementClose && index==0 && method.getName().equals("close")) {
                    failAfterStatementClose=false;
                    throw statementCloseError;
                }
                if (measure) codes[index]=0;
                return result;
            } catch (InvocationTargetException ex) {
                if (measure && ex.getCause() instanceof SQLException) {
                    if (firstError==0) firstError=System.nanoTime();
                    codes[index]=((SQLException)ex.getCause()).getErrorCode();
                }
                throw ex.getCause();
            }
        });
    }

    private void prepare(Connection active) throws Exception {
        if (phase==Phase.COMMITTED || phase==Phase.PENDING) {
            if (phase==Phase.PENDING) active.setAutoCommit(false);
            insert(active,1);
            assertEquals(phase==Phase.COMMITTED?"1:1":"0:0",rows());
        }
        cached=validation.clone();
        pair=physical();
        assertEquals("OO",closed(pair));
        assertFalse(cached[0].isClosed());
        assertFalse(cached[1].isClosed());
        if (scenario!=Scenario.PLAIN_DOWN) cached[target].close();
        if (scenario==Scenario.SESSION) abort(target,sessionId(target));
        if (scenario==Scenario.DOWN || scenario==Scenario.PLAIN_DOWN) servers[target].stop();
        if (scenario==Scenario.OTHER_DOWN) servers[1-target].stop();
        before=closed(pair);
        assertEquals(scenario!=Scenario.PLAIN_DOWN,cached[target].isClosed());
        assertFalse(cached[1-target].isClosed());
    }

    private void verifyData() throws Exception {
        String expected=phase==Phase.COMMITTED?"1:1":"0:0";
        assertEquals(expected,rows());
        checkBothReachable();
        if (phase==Phase.PENDING) {
            for (Connection a:admin) {
                a.setAutoCommit(false);
                try { insert(a,1); }
                finally { a.rollback(); a.setAutoCommit(true); }
            }
        }
    }

    private void runCase(int side, Phase p, Scenario s) throws Exception {
        target=side;
        phase=p;
        scenario=s;
        observeIsolation=true;
        start(false);
        Connection active=p==Phase.BORROW?null:pool.getConnection();
        Connection old=last();
        prepare(active);
        long start=System.nanoTime();
        armed=true;
        try {
            if (active!=null) active.close();
            else try (Connection next=pool.getConnection()) { assertNotSame(old,last()); }
        } finally { armed=false; }
        long done=System.nanoTime();
        String routes=(cluster.getBalancer().contains(db[0])?"a":"")+
                (cluster.getBalancer().contains(db[1])?"b":"");
        System.out.println("CASE "+s+" "+p+" side="+db[side].getId()+
                " before="+before+" codes="+Arrays.toString(codes)+" probes="+probes+
                " active="+routes+" old="+closed(pair)+
                " errorToRemovalUs="+(removed==0 || firstError==0 ? "-" : (removed-firstError)/1000)+
                " totalUs="+(done-start)/1000+" removed="+removals);
        assertEquals(s==Scenario.PLAIN_DOWN?90067:90007,codes[side]);
        assertEquals(s==Scenario.OTHER_DOWN?90067:0,codes[1-side]);
        assertEquals("OO",before);
        assertEquals("CC",closed(pair));
        assertTrue(cached[0].isClosed() && cached[1].isClosed());
        if (active!=null) {
            assertTrue(active.isClosed());
            assertEquals(0,pool.getNumIdle());
        }
        int survivor=s==Scenario.OTHER_DOWN?side:1-side;
        boolean down=s==Scenario.DOWN || s==Scenario.PLAIN_DOWN || s==Scenario.OTHER_DOWN;
        assertEquals(down?db[survivor].getId():"ab",routes);
        assertEquals(down?1:0,removals.size());
        if (down) assertTrue(removals.get(0).startsWith(db[1-survivor].getId()+":"));
        assertTrue(probes.isEmpty());
        if (down) assertTrue(removed>=firstError && firstError>0 && done>=removed);
        else assertEquals(0,removed);
        if (s==Scenario.STATEMENT || s==Scenario.SESSION) {
            if (active!=null) awaitEmpty();
            verifyData();
        } else {
            assertEquals(0,sessions(survivor));
            assertFalse(servers[1-survivor].isRunning(false));
        }
        // 计时后经原池借出并读取，避免只验证活动集合而遗漏实际不可用的路由。
        try (Connection replacement=pool.getConnection()) {
            assertNotSame(old,last());
            assertEquals(p==Phase.COMMITTED?1:0,query(replacement,"SELECT COUNT(*) FROM LAB"));
        }
        assertEquals(down?1:0,removals.size());
        pool.close();
        if (s==Scenario.STATEMENT || s==Scenario.SESSION) awaitEmpty();
        else assertEquals(0,sessions(survivor));
    }

    /** 相同的 A 失败、B 成功，真实业务写仍以 A 的异常为准，隔离结果不一致的 B。 */
    private void businessWriteControl() throws Exception {
        start(false);
        insert(admin[0],1);
        try (Connection c=pool.getConnection()) {
            try {
                insert(c,1);
                fail("duplicate primary key was hidden");
            } catch (SQLException ex) {
                assertEquals(23505,ex.getErrorCode());
            }
            assertEquals("1:1",rows());
            assertEquals(1,removals.size());
            assertTrue(removals.get(0).startsWith("b:"));
            assertTrue(cluster.getBalancer().contains(db[0]));
            assertFalse(cluster.getBalancer().contains(db[1]));
        }
        pool.close();
        awaitEmpty();
        System.out.println("CONTROL insert a=23505 b=success active=a");
    }

    private void readFailure(String stage, boolean borrow) throws Exception {
        observeIsolation=true;
        start(false);
        Connection c=borrow?null:pool.getConnection();
        Connection old=last();
        Connection[] pair=physical();
        cached=validation.clone();
        faultAt=stage;
        armed=true;
        try {
            if (borrow) c=pool.getConnection();
            else c.close();
        }
        finally { armed=false; }
        assertTrue(hit>=0);
        String outcome=closed(pair);
        int idle=pool.getNumIdle();
        int error=codes[hit];
        try (Connection next=borrow?c:pool.getConnection()) {
            System.out.println("READ "+stage+" borrow="+borrow+" side="+hit+" code="+error+" idle="+idle+
                    " old="+outcome+" same="+(old==last())+" calls="+originalQueries+" removed="+removals);
            assertEquals(0,query(next,"SELECT COUNT(*) FROM LAB"));
            assertTrue(error>0);
            assertEquals(0,idle);
            assertEquals("CC",outcome);
            assertNotSame(old,last());
            if (!"abortExecute".equals(stage)) {
                assertTrue(removals.isEmpty());
            } else {
                assertTrue(error==90098 || error==90067);
                assertTrue(cluster.getBalancer().contains(db[1-hit]));
                assertFalse(cluster.getBalancer().contains(db[hit]));
                assertEquals(1,removals.size());
                assertTrue(removals.get(0).startsWith(db[hit].getId()+":"));
                assertEquals(1,originalQueries);
                assertTrue(cached[0].isClosed() && cached[1].isClosed());
                assertTrue(probes.isEmpty());
            }
        }
        assertEquals("0:0",rows());
        pool.close();
        awaitEmpty();
    }

    private void disposalFailure(boolean listenerFailure) throws Exception {
        observeIsolation=true;
        start(false);
        Connection c=pool.getConnection();
        Connection old=last();
        Connection[] originals=physical();
        cached=validation.clone();
        c.setAutoCommit(false);
        insert(c,1);
        // 关闭结果集令归还校验失败。两个 close 均在驱动完成物理关闭后再注入报错。
        faultAt="next";
        RuntimeException callback = new java.util.concurrent.RejectedExecutionException("listener rejected");
        int code=listenerFailure ? 90067 : 90007;
        statementCloseError=new SQLException("injected after physical statement close",Integer.toString(code),code);
        if (listenerFailure) cluster.addListener(new net.sf.hajdbc.DatabaseClusterListener() {
            public void activated(net.sf.hajdbc.state.DatabaseEvent event) {}
            public void deactivated(net.sf.hajdbc.state.DatabaseEvent event) { throw callback; }
        });
        failAfterStatementClose=true;
        failAfterConnectionClose=true;
        armed=true;
        try { c.close(); }
        finally { armed=false; }
        assertFalse(failAfterStatementClose);
        assertFalse(failAfterConnectionClose);
        assertEquals("CC",closed(originals));
        assertTrue(cached[0].isClosed() && cached[1].isClosed());
        if (listenerFailure) {
            assertArrayEquals(new Throwable[]{callback},statementCloseError.getSuppressed());
            assertFalse(cluster.getBalancer().contains(db[0]));
            assertTrue(cluster.getBalancer().contains(db[1]));
            org.mockito.Mockito.verify(health).setState(net.sf.hajdbc.state.distributed.NodeState.offline);
        } else assertTrue(removals.isEmpty());
        assertEquals(0,pool.getNumIdle());
        awaitEmpty();
        assertEquals("0:0",rows());
        if (listenerFailure) {
            System.out.println("DISPOSE listener=rejected pending=rolledBack sessions=0");
            return;
        }
        try (Connection next=pool.getConnection()) {
            assertNotSame(old,last());
            insert(next,1);
        }
        assertEquals("1:1",rows());
        pool.close();
        awaitEmpty();
        System.out.println("DISPOSE injected=statement+connection pending=rolledBack routes=2 sessions=0");
    }

    private void bothCloseFailures(boolean statement) throws Exception {
        observeIsolation=true;
        start(false);
        Connection c=pool.getConnection();
        Connection old=last();
        Connection[] originals=physical();
        cached=validation.clone();
        c.setAutoCommit(false);
        insert(c,1);
        // 归还校验失败后由 DBCP 发起销毁。只在两个真实 close 完成后注入相同错误码。
        SQLException[] errors={new SQLException("A","90067",90067),new SQLException("B","90067",90067)};
        if (statement) bothStatementErrors=errors;
        else bothConnectionErrors=errors;
        faultAt="next";
        armed=true;
        try { c.close(); }
        finally {
            armed=false;
            bothStatementErrors=null;
            bothConnectionErrors=null;
        }
        assertArrayEquals(new Throwable[]{errors[1]},errors[0].getSuppressed());
        assertTrue(removals.isEmpty());
        assertEquals(2,cluster.getBalancer().size());
        org.mockito.Mockito.verify(health,org.mockito.Mockito.never()).setState(net.sf.hajdbc.state.distributed.NodeState.offline);
        assertEquals(0,pool.getNumIdle());
        assertEquals("CC",closed(originals));
        assertTrue(cached[0].isClosed() && cached[1].isClosed());
        awaitEmpty();
        assertEquals("0:0",rows());
        try (Connection next=pool.getConnection()) {
            assertNotSame(old,last());
            insert(next,1);
        }
        assertEquals("1:1",rows());
        pool.close();
        awaitEmpty();
        System.out.println("BOTH statement="+statement+" code=90067 routes=2 pending=rolledBack sessions=0 newWrite=1:1");
    }

    private void beforePhysicalClose() throws Exception {
        observeIsolation=true;
        start(false);
        Connection c=pool.getConnection();
        Connection[] originals=physical();
        cached=validation.clone();
        c.setAutoCommit(false);
        insert(c,1);
        faultAt="next";
        failBeforeConnectionClose=true;
        armed=true;
        try {
            c.close();
            assertFalse(failBeforeConnectionClose);
            assertEquals(0,pool.getNumIdle());
            assertEquals("0:0",rows());
            System.out.println("BEFORE_CLOSE old="+closed(originals)+" sessions="+sessions(0)+":"+sessions(1));
            assertEquals("CC",closed(originals));
            awaitEmpty();
            insert(admin[0],1);
            insert(admin[1],1);
            assertEquals("1:1",rows());
        } finally {
            armed=false;
            for (Connection old:originals) old.close();
        }
    }

    private void notificationFailure(int side) throws Exception {
        start(false);
        net.sf.hajdbc.state.StateManager manager=org.mockito.Mockito.mock(net.sf.hajdbc.state.StateManager.class);
        net.sf.hajdbc.DatabaseClusterListener listener=org.mockito.Mockito.mock(net.sf.hajdbc.DatabaseClusterListener.class);
        RuntimeException first=new IllegalStateException("state failure");
        RuntimeException second=new IllegalStateException("listener failure");
        org.mockito.Mockito.doThrow(first).when(manager).deactivated(org.mockito.Mockito.any());
        org.mockito.Mockito.doThrow(second).when(listener).deactivated(org.mockito.Mockito.any());
        cluster.addListener(listener);
        try {
            cluster.deactivate(db[side],manager,cluster.getBalancer().getDatabases());
            fail();
        } catch (IllegalStateException error) {
            assertSame(first,error);
            assertArrayEquals(new Throwable[]{second},error.getSuppressed());
        }
        assertFalse(db[side].isActive());
        assertFalse(cluster.getBalancer().contains(db[side]));
        assertTrue(cluster.getBalancer().contains(db[1-side]));
        org.mockito.Mockito.verify(health,org.mockito.Mockito.times(side==0 ? 1 : 0))
                .setState(net.sf.hajdbc.state.distributed.NodeState.offline);
        pool.close();
        awaitEmpty();
        System.out.println("NOTIFY side="+side+" offline="+(side==0)+" sessions=0");
    }

    private void returnAfterStop() throws Exception {
        observeIsolation=true;
        start(false);
        Connection borrowed=pool.getConnection();
        Connection[] pair=physical();
        borrowed.setAutoCommit(false);
        insert(borrowed,1);
        try {
            Driver.stop(id);
            pool.close();
            try { borrowed.close(); } catch (SQLException stopped) {
                System.out.println("STOP return error="+stopped.getClass().getSimpleName());
            }
            assertEquals("CC",closed(pair));
            awaitEmpty();
            assertEquals("0:0",rows());
            assertEquals(0,pool.getNumActive());
            assertTrue(removals.isEmpty());
            System.out.println("STOP borrowed pending=rolledBack sessions=0");
        } finally {
            for (Connection physical:pair) physical.close();
        }
    }

    private void stopOrder(boolean clusterFirst) throws Exception {
        observeIsolation=true;
        start(false);
        try (Connection borrowed=pool.getConnection()) { assertEquals(0, query(borrowed,"SELECT COUNT(*) FROM LAB")); }
        Connection[] pair=physical();
        PreparedStatement[] statements=validation.clone();
        assertEquals(1,pool.getNumIdle());
        try {
            if (clusterFirst) Driver.stop(id);
            pool.close();
            if (!clusterFirst) Driver.stop(id);
            System.out.println("STOP clusterFirst="+clusterFirst+" old="+closed(pair)+" sessions="+sessions(0)+":"+sessions(1));
            assertEquals("CC",closed(pair));
            awaitEmpty();
            assertTrue(statements[0].isClosed() && statements[1].isClosed());
            assertTrue(removals.isEmpty());
        } finally {
            for (Connection physical:pair) physical.close();
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean statement:new boolean[]{true,false})
            try(H2CachedStatementLab lab=new H2CachedStatementLab()) { lab.bothCloseFailures(statement); }
        try(H2CachedStatementLab lab=new H2CachedStatementLab()) { lab.returnAfterStop(); }
        for (int side=0;side<2;side++)
            try(H2CachedStatementLab lab=new H2CachedStatementLab()) { lab.notificationFailure(side); }
        for (boolean clusterFirst:new boolean[]{false,true})
            try(H2CachedStatementLab lab=new H2CachedStatementLab()) { lab.stopOrder(clusterFirst); }
        try(H2CachedStatementLab lab=new H2CachedStatementLab()) { lab.beforePhysicalClose(); }
        for (boolean listener:new boolean[]{false,true})
            try(H2CachedStatementLab lab=new H2CachedStatementLab()) { lab.disposalFailure(listener); }
        for (boolean borrow:new boolean[]{false,true})
            for (String stage:new String[]{"getResultSetConcurrency","executeQuery","next","abortExecute"})
                try (H2CachedStatementLab lab=new H2CachedStatementLab()) { lab.readFailure(stage,borrow); }
        try (H2CachedStatementLab lab=new H2CachedStatementLab()) {
            lab.businessWriteControl();
        }
        for (int side=0;side<2;side++) {
            for (Phase phase:Phase.values()) try(H2CachedStatementLab lab=new H2CachedStatementLab()) {
                lab.runCase(side,phase,Scenario.STATEMENT);
            }
            for (Scenario scenario:new Scenario[]{Scenario.SESSION,Scenario.DOWN,Scenario.OTHER_DOWN,Scenario.PLAIN_DOWN})
                try(H2CachedStatementLab lab=new H2CachedStatementLab()) {
                    lab.runCase(side,Phase.RETURN,scenario);
                }
        }
    }
}
