package net.sf.hajdbc.sql;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

/** 双 H2 物理结果、连接归还、按主库处理分歧以及并发摘库回归。 */
public final class H2ManualNegativeLab extends H2DbcpLab {
    final CountDownLatch parked = new CountDownLatch(1), release = new CountDownLatch(1);
    final AtomicInteger hits = new AtomicInteger();
    volatile String fault = "";
    int side;
    boolean reverse;
    @Override String databaseId(int index) { return super.databaseId(reverse ? 1-index : index); }
    volatile Connection delayed;
    final java.util.List<Connection> opened = new CopyOnWriteArrayList<>();

    @Override <T> T observe(Class<T> api, T actual, int index) {
        T base = super.observe(api, actual, index);
        if (api != Connection.class) return base;
        T wrapped = api.cast(Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{api}, (p,m,args) -> {
            String name = m.getName();
            if ((name.equals("commit") || (name.equals("setAutoCommit") && Boolean.TRUE.equals(args[0]))) && p == delayed) {
                parked.countDown();
                if (!release.await(15, TimeUnit.SECONDS)) throw new AssertionError("commit barrier");
            } else if (fault.equals("unknown") && (name.equals("commit")
                    || (name.equals("setAutoCommit") && Boolean.TRUE.equals(args[0])))) {
                if (index == side) ((Connection) actual).rollback();
                else ((Connection) actual).commit();
                hits.incrementAndGet();
                throw new SQLException("commit reply lost", "40001", 40001);
            } else if (index == side) {
                if (fault.equals("split") && name.equals("commit")) {
                    ((Connection) actual).rollback();
                    hits.incrementAndGet();
                    throw new SQLException("injected rollback", "40001", 40001);
                }
                if ((fault.equals("save") && name.equals("rollback") && args != null) ||
                        (fault.equals("pool") && name.equals("rollback") && args == null) ||
                        (fault.equals("batch") && name.equals("getAutoCommit"))) {
                    if (hits.getAndIncrement() == 0) throw new SQLException("lab " + fault,"HY000",50000);
                }
            }
            try {
                Object result=m.invoke(base,args);
                if (fault.equals("poison") && index==side && result instanceof PreparedStatement) {
                    return Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{PreparedStatement.class},
                            (statement,method,params)->{
                                if (method.getName().equals("clearBatch")) throw new SQLException("clear failed","HY000");
                                try { return method.invoke(result,params); }
                                catch (InvocationTargetException e) { throw e.getCause(); }
                            });
                }
                return result;
            }
            catch (InvocationTargetException e) { throw e.getCause(); }
        }));
        opened.add((Connection) wrapped);
        return wrapped;
    }

    interface Action { void run() throws SQLException; }
    static String outcome(Action action) {
        try { action.run(); return "OK"; }
        catch (SQLException e) { return error(e); }
    }
    String ids(int i) throws SQLException {
        try (Statement s=admin[i].createStatement(); ResultSet r=s.executeQuery("SELECT ID FROM LAB ORDER BY ID")) {
            java.util.List<Integer> values=new java.util.ArrayList<>();
            while (r.next()) values.add(r.getInt(1));
            return values.toString();
        }
    }
    String status() throws SQLException {
        return " A="+ids(0)+" B="+ids(1)+" routes="+cluster.getBalancer().getDatabases();
    }
    void mismatch(Connection c,String name) throws Exception {
        try(Statement s=admin[side].createStatement()){s.executeUpdate("INSERT INTO LAB VALUES(1)");}
        insert(c,10);
        int[] count={-1};
        String write;
        try(Statement s=c.createStatement()){
            String sql="UPDATE LAB SET ID=2 WHERE ID=1";
            if (name.equals("execute")) write=outcome(()->s.execute(sql));
            else if (name.equals("counts")) {
                s.addBatch(sql);
                write=outcome(s::executeBatch);
            } else write=outcome(()->count[0]=s.executeUpdate(name.equals("unique") ?
                    "INSERT INTO LAB VALUES(1)" : sql));
        }
        String commit=outcome(c::commit);
        System.out.println("OBS "+name+" reverse="+reverse+" existing="+side+" write="+write+" count="+count[0]
                +" commit="+commit+status());
        assertEquals(name.equals("unique")?"23505/23505":"25000/0",write);
        checkRollback(c,commit,side);
    }
    void checkRollback(Connection c,String commit,int seeded) throws Exception {
        assertEquals("25000/0",commit);
        assertEquals(2,cluster.getBalancer().size());
        assertTrue(removals.isEmpty());
        for(int i=0;i<2;i++) assertEquals(i==seeded?"[1]":"[]",ids(i));
        assertEquals("25000/0",outcome(()->c.setAutoCommit(true)));
        c.rollback();
        insert(c,30);
        c.commit();
        for(int i=0;i<2;i++) assertEquals(i==seeded?"[1, 30]":"[30]",ids(i));
    }
    void save(Connection c) throws Exception {
        insert(c,10);
        Savepoint p=c.setSavepoint();
        insert(c,20);
        fault="save";
        String partial=outcome(()->c.rollback(p));
        fault="";
        assertEquals(1,hits.get());
        String commit=outcome(c::commit);
        System.out.println("OBS save reverse="+reverse+" failed="+side+" partial="+partial+" commit="+commit+status());
        assertEquals("HY000/50000",partial);
        checkRollback(c,commit,-1);
    }
    void poolFailure(Connection c) throws Exception {
        Connection old=last();
        Connection[] pair=physical();
        insert(c,10);
        fault="pool";
        String close=outcome(c::close);
        fault="";
        assertTrue(hits.get()>0);
        String slots=pool.getNumActive()+"/"+pool.getNumIdle();
        assertEquals("0/0",slots);
        assertEquals("CC",closed(pair));
        try(Connection next=pool.getConnection()){
            assertNotSame(old,last());
            insert(next,30);
            System.out.println("OBS pool side="+side+" return="+close+" active/idle="+slots
                    +" closed="+closed(pair)+" reused="+(old==last())+status());
        }
    }
    void batch(Connection c,boolean poison) throws Exception {
        if (poison) fault="poison";
        try(PreparedStatement s=c.prepareStatement("INSERT INTO LAB VALUES(?)")){
            s.setInt(1,10);
            s.addBatch();
            fault="batch";
            String first=outcome(s::executeBatch);
            fault="";
            assertTrue(hits.get()>0);
            assertFalse(first.equals("OK"));
            c.rollback();
            if (poison) {
                assertEquals("07000/0",outcome(s::executeBatch));
                assertEquals("[]",ids(0));
                assertEquals("[]",ids(1));
                System.out.println("OBS poison side="+side+" reuse rejected"+status());
                return;
            }
            s.setInt(1,20);
            s.addBatch();
            String result=java.util.Arrays.toString(s.executeBatch());
            c.commit();
            System.out.println("OBS batch first="+first+" next="+result+" commit=OK"+status());
            assertEquals("[1]",result);
            assertEquals("[20]",ids(0));
            assertEquals("[20]",ids(1));
        }
    }
    void split(Connection c) throws Exception {
        insert(c,10);
        fault="split";
        String result=outcome(c::commit);
        fault="";
        assertEquals(1,hits.get());
        String next=outcome(()->insert(c,99));
        System.out.println("OBS split failed="+side+" result="+result+status()+" next="+next);
        int primary = host ? 0 : 1;
        assertEquals(missingReply || staleRole || side == primary ? "08007/0" : "OK",result);
        assertEquals(staleRole ? 0 : 1,notifications);
        if (staleRole) assertEquals(2,cluster.getBalancer().size());
        else assertEquals(java.util.Collections.singleton(db[primary]),cluster.getBalancer().getDatabases());
        assertTrue(removals.isEmpty());
        assertNotEquals("OK",next);
        // 已获准的另一笔提交可能已在一端完成，此处只核对本事务和被隔离的新写。
        for(int i=0;i<2;i++) try(Statement s=admin[i].createStatement();
                ResultSet r=s.executeQuery("SELECT ID FROM LAB WHERE ID IN (10,99)")) {
            if(i!=side) {
                assertTrue(r.next());
                assertEquals(10,r.getInt(1));
            }
            assertFalse(r.next());
        }
    }
    void unknown(Connection c, boolean implicit) throws Exception {
        insert(c,10);
        fault="unknown";
        String result=outcome(()->{ if (implicit) c.setAutoCommit(true); else c.commit(); });
        fault="";
        int primary=host ? 0 : 1;
        System.out.println("OBS unknown primary="+primary+" rollback="+side+" implicit="+implicit+" result="+result+status());
        assertEquals(2,hits.get());
        assertEquals("08007/0",result);
        assertEquals("[]",ids(side));
        assertEquals("[10]",ids(1-side));
        assertEquals(java.util.Collections.singleton(db[primary]),cluster.getBalancer().getDatabases());
        assertEquals(1,notifications);
        assertNotEquals("OK",outcome(()->insert(c,99)));
        // 池容量为一，先归还已作废的连接，确保没有遗留占位。
        c.close();
        assertEquals(0,pool.getNumActive());
        try(Connection fresh=pool.getConnection(); Statement query=fresh.createStatement();
                ResultSet rows=query.executeQuery("SELECT COUNT(*) FROM LAB WHERE ID=10")) {
            assertTrue(rows.next());
            assertEquals(primary==side?0:1,rows.getInt(1));
        }
    }
    void concurrent(Connection first,boolean implicit) throws Exception {
        pool.setMaxTotal(2);
        insert(first,20);
        delayed=physical()[1];
        Connection second=pool.getConnection();
        try {
            second.setAutoCommit(false);
            FutureTask<String> late=new FutureTask<>(()->outcome(()->{
                if (implicit) first.setAutoCommit(true);
                else first.commit();
            }));
            Thread thread=new Thread(late,"lab-late");
            thread.start();
            try {
                assertTrue(parked.await(5,TimeUnit.SECONDS));
                split(second);
                assertFalse(late.isDone());
                assertEquals(java.util.Collections.singleton(db[0]), cluster.getBalancer().getDatabases());
            } finally {
                release.countDown();
                thread.join(10000);
                assertFalse(thread.isAlive());
            }
            System.out.println("OBS late implicit="+implicit+" result="+late.get()+status());
            // 另一笔事务先摘库不能替代本次分歧的确认。主库已落地，禁止自动重放。
            assertEquals("08007/0",late.get());
            assertEquals(side==0?"[20]":"[10, 20]",ids(0));
            assertEquals(side==0?"[10]":"[]",ids(1));
        } finally {outcome(second::close);}
    }
    void runCase(String name,int index) throws Exception {
        side=index%2;
        reverse=index>=2;
        observeIsolation=true;
        simulateElection=true;
        start(false);
        Connection c=pool.getConnection();
        try {
            c.setAutoCommit(false);
            switch(name) {
                case "unique": case "count": case "execute": case "counts": mismatch(c,name);break;
                case "save": save(c);break;
                case "pool": poolFailure(c);break;
                case "batch": case "poison": batch(c,name.equals("poison"));break;
                case "unknown": case "unknownPeer":
                    host=name.equals("unknown"); unknown(c,reverse);break;
                case "peer": host=false; split(c);break;
                case "missing": missingReply=true; split(c);break;
                case "deliver":
                    host=side==1;
                    assertFalse(cluster.deactivateH2Replica(db[1-side],db[side].getId(),-1));
                    assertEquals(2,cluster.getBalancer().size());
                    assertTrue(cluster.deactivateH2Replica(db[side],db[1-side].getId(),-1));
                    assertEquals(java.util.Collections.singleton(db[1-side]),cluster.getBalancer().getDatabases());
                    assertEquals(0,notifications);
                    break;
                case "stale": staleRole=true; split(c);break;
                case "split": split(c);break;
                case "concurrent": case "implicit":
                    concurrent(c,name.equals("implicit"));break;
                default: throw new AssertionError();
            }
        } finally {
            release.countDown();
            fault="";
            outcome(c::close);
            pool.close();
            for(Connection branch:opened) branch.close();
            awaitEmpty();
        }
    }
    public static void main(String[] args) throws Exception {
        int failures=0;
        for(String name:new String[]{"unique","count","execute","counts","save","pool","batch","poison","split","peer","missing","deliver","stale","concurrent","implicit","unknown","unknownPeer"})
            for(int i=0;i<(name.matches("unique|count|execute|counts|save|split|peer|unknown|unknownPeer")?4:2);i++)
                try(H2ManualNegativeLab lab=new H2ManualNegativeLab()){
                    lab.runCase(name,i);
                } catch(Exception|AssertionError e){
                    System.out.println("OBS ERROR "+name+" "+i+" "+e);
                    e.printStackTrace();
                    failures++;
                }
        assertEquals(0,failures);
    }
}
