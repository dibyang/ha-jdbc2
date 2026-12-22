package net.sf.hajdbc.sql;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import net.sf.hajdbc.distributed.jgroups.AddressMember;
import net.sf.hajdbc.state.health.ClusterHealthImpl;
import net.sf.hajdbc.state.health.NodeHealth;

/** 仅用于本机实验。两个独立 JVM 各自拥有一个文件库和一份强制落盘的事务登记簿。 */
public final class H2CommitLab {
    static final int FRAME = 32;
    static final String JDBC = "jdbc:h2:./data;WRITE_DELAY=0;DB_CLOSE_ON_EXIT=FALSE";
    static final int INSERT=1, BEGIN=2, COMMIT=3, DONE=4, PING=5, STATE=6, ROW=7, EXIT=8, LOST=9;
    static final int ROLLBACK=11, COMMIT_WITHOUT_REPLY=12;
    static final int PREPARE=13, FINISH=14, IN_DOUBT=15, ABORT=16;

    /** 实验固定集群、两端身份和代次。事务号只在本轮目录内唯一。 */
    static final class Journal implements AutoCloseable {
        final FileChannel file;
        final Set<Long> pending = new HashSet<>();
        final long identity;
        Journal(long identity) throws IOException {
            this.identity=identity;
            file=FileChannel.open(Paths.get("pending.bin"), StandardOpenOption.READ, StandardOpenOption.WRITE);
        }
        int check(byte[] bytes) {
            CRC32 crc=new CRC32();
            crc.update(bytes,0,FRAME-4);
            return (int)crc.getValue();
        }
        void load() throws IOException {
            ByteBuffer b=ByteBuffer.allocate(FRAME);
            while (file.position()<file.size()) {
                b.clear();
                while (b.hasRemaining()) if (file.read(b)<0) throw new IOException("partial record");
                b.flip();
                if (b.getLong()!=identity || b.getLong()!=1L) throw new IOException("wrong scope");
                long id=b.getLong();
                int op=b.getInt();
                if (b.getInt()!=check(b.array()) || !apply(op,id)) throw new IOException("invalid record");
            }
        }
        boolean apply(int op,long id) {
            return op==BEGIN ? pending.add(id) : op==DONE && pending.remove(id);
        }
        void record(int op,long id) throws IOException {
            if (!apply(op,id)) throw new IOException("invalid transaction");
            ByteBuffer b=ByteBuffer.allocate(FRAME);
            b.putLong(identity).putLong(1L).putLong(id).putInt(op);
            b.putInt(check(b.array())).flip();
            while (b.hasRemaining()) file.write(b);
            file.force(true);
        }
        public void close() throws IOException { file.close(); }
    }

    /** 子进程以回环 TCP 接收实验指令。断链后只等待测试父进程终止，避免优雅关闭掩盖崩溃。 */
    public static final class Worker {
        public static void main(String[] args) throws Exception {
            try (Socket s=new Socket("127.0.0.1",Integer.parseInt(args[0]));
                 Connection c=DriverManager.getConnection(JDBC);
                 Statement st=c.createStatement(); Journal log=new Journal(Long.parseLong(args[1]))) {
                s.setTcpNoDelay(true);
                s.setSoTimeout(30000);
                DataInputStream in=new DataInputStream(s.getInputStream());
                DataOutputStream out=new DataOutputStream(s.getOutputStream());
                st.execute("CREATE TABLE IF NOT EXISTS LAB(ID BIGINT PRIMARY KEY)");
                c.setAutoCommit(false);
                try { log.load(); }
                catch(IOException bad) { out.writeInt(-1); return; }
                out.writeInt(log.pending.size());
                try (PreparedStatement insert=c.prepareStatement("INSERT INTO LAB VALUES(?)")) {
                    while(true) {
                        int op=in.readInt();
                        long id=in.readLong();
                        int result=0;
                        switch(op) {
                            case INSERT: insert.setLong(1,id); insert.executeUpdate(); break;
                            case BEGIN: case DONE: log.record(op,id); break;
                            case LOST:
                                log.record(BEGIN,id);
                                s.shutdownOutput();
                                in.read();
                                return;
                            case COMMIT: c.commit(); break;
                            case COMMIT_WITHOUT_REPLY: c.commit(); continue;
                            case ROLLBACK: c.rollback(); break;
                            case PREPARE: st.execute("PREPARE COMMIT LAB_TX_"+id); break;
                            case FINISH: st.execute("COMMIT TRANSACTION LAB_TX_"+id); break;
                            case ABORT: st.execute("ROLLBACK TRANSACTION LAB_TX_"+id); break;
                            case IN_DOUBT:
                                try(ResultSet r=st.executeQuery("SELECT TRANSACTION_NAME FROM INFORMATION_SCHEMA.IN_DOUBT")) {
                                    while(r.next()) {
                                        if (!("LAB_TX_"+id).equals(r.getString(1))) throw new SQLException("unexpected transaction");
                                        result++;
                                    }
                                }
                                break;
                            case PING: break;
                            case STATE: result=log.pending.size(); break;
                            case 10:
                                try(ResultSet r=st.executeQuery("SELECT COUNT(*) FROM LAB WHERE ID BETWEEN 1 AND "+id)) {
                                    r.next(); result=r.getInt(1);
                                }
                                break;
                            case ROW:
                                try(ResultSet r=st.executeQuery("SELECT COUNT(*) FROM LAB WHERE ID="+id)) {
                                    r.next(); result=r.getInt(1);
                                }
                                break;
                            case EXIT: return;
                            default: throw new IOException("bad command");
                        }
                        out.writeInt(result);
                    }
                }
            }
        }
    }

    static final class Node implements AutoCloseable {
        final Path dir;
        final int side;
        Process child;
        Socket socket;
        DataInputStream in;
        DataOutputStream out;
        Node(Path root,int side) throws IOException {
            this.side=side;
            dir=Files.createDirectory(root.resolve("node"+side));
            Files.createFile(dir.resolve("pending.bin"));
        }
        int start() throws Exception {
            try (ServerSocket server=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
                server.setSoTimeout(15000);
                String cp=location(Worker.class)+File.pathSeparator+location(org.h2.Driver.class);
                child=new ProcessBuilder(System.getProperty("java.home")+"/bin/java","-Xmx96m","-cp",cp,
                        Worker.class.getName(),""+server.getLocalPort(),""+side)
                        .directory(dir.toFile()).redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(dir.resolve("worker.log").toFile())).start();
                socket=server.accept();
                socket.setSoTimeout(15000);
                socket.setTcpNoDelay(true);
                in=new DataInputStream(socket.getInputStream());
                out=new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                return in.readInt();
            }
        }
        String location(Class<?> type) throws Exception {
            return new File(type.getProtectionDomain().getCodeSource().getLocation().toURI()).getAbsolutePath();
        }
        void send(int op,long id) throws IOException {
            out.writeInt(op); out.writeLong(id); out.flush();
        }
        int call(int op,long id) throws IOException {
            send(op,id); return in.readInt();
        }
        void crash() throws Exception {
            if (child!=null) {
                child.destroyForcibly();
                assertTrue(child.waitFor(10,TimeUnit.SECONDS));
                child=null;
            }
            if(socket!=null) socket.close();
            socket=null; out=null;
        }
        public void close() throws Exception {
            try {
                if(child!=null && child.isAlive() && out!=null && !socket.isClosed()) {
                    send(EXIT,0);
                    assertTrue(child.waitFor(10,TimeUnit.SECONDS));
                }
            } finally { crash(); }
        }
    }

    static void both(Node a,Node b,int op,long id) throws IOException {
        a.send(op,id); b.send(op,id);
        assertEquals(0,a.in.readInt()); assertEquals(0,b.in.readInt());
    }
    static long id;
    static void bench(Node a,Node b,int mode,int n,int round) throws Exception {
        long[] latency=new long[n];
        long bytes=Files.size(a.dir.resolve("pending.bin"))+Files.size(b.dir.resolve("pending.bin"));
        long start=System.nanoTime();
        for(int i=0;i<n;i++) {
            both(a,b,INSERT,++id);
            long t=System.nanoTime();
            if(mode==3) {
                both(a,b,PREPARE,id);
                both(a,b,FINISH,id);
            } else {
                if(mode!=0) both(a,b,mode==1?PING:BEGIN,id);
                both(a,b,COMMIT,id);
                if(mode!=0) both(a,b,mode==1?PING:DONE,id);
            }
            latency[i]=System.nanoTime()-t;
        }
        long elapsed=System.nanoTime()-start;
        Arrays.sort(latency);
        long delta=Files.size(a.dir.resolve("pending.bin"))+Files.size(b.dir.resolve("pending.bin"))-bytes;
        assertEquals(mode==2 ? 4L*FRAME*n : 0L,delta);
        assertEquals(0,a.call(STATE,0)); assertEquals(0,b.call(STATE,0));
        System.out.printf(Locale.ROOT,"BENCH round=%d mode=%d n=%d tps=%.1f p50=%.3f p95=%.3f p99=%.3f bytes=%d%n",
                round,mode,n,n*1e9/elapsed,latency[n/2-1]/1e6,latency[n*95/100-1]/1e6,latency[n*99/100-1]/1e6,delta);
    }

    /** 只验证现有候选过滤函数。未模拟仲裁、成员发现或实际角色切换。 */
    static boolean candidate(ClusterHealthImpl health,int pending) throws Exception {
        NodeHealth snapshot=new NodeHealth();
        snapshot.setLocal(10);
        snapshot.setArbiter(1);
        snapshot.setRecoveryEligible(pending==0);
        java.lang.reflect.Method select=ClusterHealthImpl.class.getDeclaredMethod("findNodeByToken",Map.class);
        select.setAccessible(true);
        return select.invoke(health,Collections.singletonMap(new AddressMember(org.jgroups.util.UUID.randomUUID()),snapshot))!=null;
    }

    static void fault(Path root,ClusterHealthImpl health,int cut,int pa,int pb,int ra,int rb) throws Exception {
        Path path=Files.createDirectory(root.resolve("cut"+cut));
        try(Node a=new Node(path,1); Node b=new Node(path,2)) {
            assertEquals(0,a.start()); assertEquals(0,b.start());
            both(a,b,INSERT,1);
            if(cut==10) {
                a.call(BEGIN,1);
            } else if(cut==1) {
                a.call(BEGIN,1);
                try { b.call(LOST,1); fail("missing disconnect"); }
                catch(EOFException expected) { /* B 已落盘，A 未收到回执 */ }
            } else {
                if(cut!=0) both(a,b,BEGIN,1);
                if(cut==2 || cut==0 || cut==9) {
                    a.call(COMMIT,1);
                    b.socket.close();
                } else if(cut==3) {
                    b.call(COMMIT,1);
                    a.socket.close();
                } else if(cut>=4 && cut<=7) {
                    both(a,b,COMMIT,1);
                    if(cut==5) a.call(DONE,1);
                    if(cut==6) both(a,b,DONE,1);
                    if(cut==7) {
                        both(a,b,BEGIN,2);
                        both(a,b,DONE,1);
                        assertEquals(1,b.call(STATE,0));
                    }
                }
            }
            a.crash(); b.crash();
            if(cut==8) Files.write(b.dir.resolve("pending.bin"),new byte[]{1},StandardOpenOption.APPEND);
            // 负对照：模拟完整丢失最后一条记录，并非断电实测。
            if(cut==9) try(FileChannel f=FileChannel.open(b.dir.resolve("pending.bin"),StandardOpenOption.WRITE)) {
                f.truncate(0);
                f.force(true);
            }
            int right=b.start();
            assertEquals(pb,right);
            boolean eligible=candidate(health,right);
            assertEquals(pb==0,eligible);
            if(right>=0) assertEquals(rb,b.call(ROW,1));
            int left=a.start();
            assertEquals(pa,left);
            assertEquals(pa==0,candidate(health,left));
            assertEquals(ra,a.call(ROW,1));
            System.out.println("CUT "+cut+" pending="+left+"/"+right+" rows="+ra+"/"+rb+" Bcandidate="+eligible);
        }
    }

    /** 测试端复用登记簿存放异常。正常路径不写记录，只有检测到分歧的一侧有机会报告。 */
    static String afterFailure(Path root,ClusterHealthImpl health,String scenario,boolean commitA,
                               boolean commitB,boolean reported,boolean delivered) throws Exception {
        Path dir=Files.createDirectory(root.resolve(scenario));
        try(Node a=new Node(dir,1); Node b=new Node(dir,2)) {
            assertEquals(0,a.start()); assertEquals(0,b.start());
            // 第一笔是已确认双写；第二笔模拟断链前的两个独立物理终局。
            both(a,b,INSERT,1);
            both(a,b,COMMIT,1);
            both(a,b,INSERT,2);
            if ("lost-reply".equals(scenario)) {
                // 丢弃提交响应，独立的异常通知仍可送达。
                b.send(COMMIT_WITHOUT_REPLY,2);
                b.socket.setSoTimeout(300);
                try { b.in.readInt(); fail("unexpected commit reply"); }
                catch(SocketTimeoutException expected) { /* 提交结果未知 */ }
                finally { b.socket.setSoTimeout(15000); }
            } else assertEquals(0,b.call(commitB?COMMIT:ROLLBACK,2));
            boolean orderly="orderly".equals(scenario);
            if(!delivered && !orderly) b.socket.close();
            assertEquals(0,a.call(commitA?COMMIT:ROLLBACK,2));
            if(reported) assertEquals(0,a.call(BEGIN,2));
            if(delivered) assertEquals(0,b.call(BEGIN,2));
            if(orderly) {
                for(Node n:Arrays.asList(a,b)) {
                    n.send(EXIT,0);
                    assertTrue(n.child.waitFor(10,TimeUnit.SECONDS));
                    assertEquals(0,n.child.exitValue());
                }
            }
            a.crash(); b.crash();

            int marker=b.start();
            assertEquals(delivered?1:0,marker);
            assertEquals(1,b.call(ROW,1));
            int second=b.call(ROW,2);
            assertEquals(commitB?1:0,second);
            boolean elected=candidate(health,marker);
            assertEquals(!delivered,elected);
            String local="rows=1,"+second+" marker="+marker+" Bcandidate="+elected;
            int source=a.start();
            assertEquals(reported?1:0,source);
            assertEquals(1,a.call(ROW,1));
            assertEquals(commitA?1:0,a.call(ROW,2));
            System.out.println("AFTER "+scenario+" Arow2="+(commitA?1:0)+" Amarker="+source+" B "+local);
            if(reported && !delivered) {
                // 只模拟重连后的补送；它不能追溯阻止 B 已有的候选资格。
                assertEquals(0,b.call(BEGIN,2));
                b.crash();
                assertEquals(1,b.start());
                assertFalse(candidate(health,b.call(STATE,0)));
                assertEquals(second,b.call(ROW,2));
                System.out.println("REJOIN "+scenario+" Bcandidate=false");
            }
            return local;
        }
    }

    static void failureOnly(Path root) throws Exception {
        ClusterHealthImpl health=mock(ClusterHealthImpl.class,CALLS_REAL_METHODS);
        String rolledBack=afterFailure(root,health,"rollback",false,false,false,false);
        String committed=afterFailure(root,health,"commit",true,true,false,false);
        assertEquals(committed,afterFailure(root,health,"orderly",true,true,false,false));
        assertEquals(rolledBack,afterFailure(root,health,"A-only",true,false,true,false));
        assertEquals(committed,afterFailure(root,health,"B-only",false,true,true,false));
        assertEquals(rolledBack,afterFailure(root,health,"before-record",true,false,false,false));
        afterFailure(root,health,"delivered",true,false,true,true);
        afterFailure(root,health,"lost-reply",true,true,true,true);
        System.out.println("AFTER completed=8 matched_local_pairs=4");
    }

    /** 原生预提交实验。只观察终局，不能根据备端的本地记录猜测提交或回滚。 */
    static void nativeCut(Path root, ClusterHealthImpl health,String name,int actionA,int actionB) throws Exception {
        Path dir=Files.createDirectory(root.resolve(name));
        try(Node a=new Node(dir,1); Node b=new Node(dir,2)) {
            assertEquals(0,a.start()); assertEquals(0,b.start());
            both(a,b,INSERT,1);
            both(a,b,COMMIT,1);
            both(a,b,INSERT,2);
            both(a,b,PREPARE,2);
            if(actionB!=0) b.call(actionB,2);
            // 断开 B，只有 A 知道最终决定。两端随后终止，B 先独立重开。
            b.socket.close();
            if(actionA!=0) a.call(actionA,2);
            a.crash(); b.crash();
            assertEquals(0,b.start());
            int pb=b.call(IN_DOUBT,2), rb=b.call(ROW,2);
            boolean eligible=candidate(health,pb);
            assertEquals(0,a.start());
            int pa=a.call(IN_DOUBT,2), ra=a.call(ROW,2);
            System.out.println("NATIVE "+name+" pending="+pa+"/"+pb+" rows="+ra+"/"+rb+" Bcandidate="+eligible);
            assertEquals(1,a.call(ROW,1)); assertEquals(1,b.call(ROW,1));
            assertEquals(actionA==FINISH?1:0,ra);
            assertEquals(actionB==FINISH?1:0,rb);
            assertEquals(actionA==0?1:0,pa);
            assertEquals(actionB==0?1:0,pb);
            assertEquals(pb==0,eligible);
        }
    }

    static void nativePrepare(Path root) throws Exception {
        try(Node a=new Node(root,1); Node b=new Node(root,2)) {
            assertEquals(0,a.start()); assertEquals(0,b.start());
            for(int mode:new int[]{0,3}) bench(a,b,mode,100,0);
            for(int r=1;r<=3;r++) {
                bench(a,b,r%2==1?0:3,1000,r);
                bench(a,b,r%2==1?3:0,1000,r);
            }
            a.crash(); b.crash();
            assertEquals(0,b.start()); assertEquals(0,a.start());
            for(Node n:Arrays.asList(a,b)) {
                assertEquals(id,n.call(10,id));
                assertEquals(0,n.call(IN_DOUBT,id));
            }
            System.out.println("NATIVE reopened rows="+id+" per side");
        }
        ClusterHealthImpl health=mock(ClusterHealthImpl.class,CALLS_REAL_METHODS);
        nativeCut(root,health,"normal",FINISH,FINISH);
        nativeCut(root,health,"both-prepared",0,0);
        nativeCut(root,health,"A-committed",FINISH,0);
        nativeCut(root,health,"A-aborted",ABORT,0);
        nativeCut(root,health,"B-committed",0,FINISH);
        nativeCut(root,health,"explicit-rollback",FINISH,ROLLBACK);
    }

    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory(Paths.get(".").toAbsolutePath(),"dual-");
        System.setProperty("app.root",root.toString());
        System.out.println("ROOT "+root+" JDK="+System.getProperty("java.version")+" H2="+locationOfDriver());
        if(args.length==1 && args[0].equals("nativePrepare")) {
            nativePrepare(root);
            return;
        }
        if(args.length==1 && args[0].equals("failureOnly")) {
            failureOnly(root);
            return;
        }
        try(Node a=new Node(root,1); Node b=new Node(root,2)) {
            assertEquals(0,a.start()); assertEquals(0,b.start());
            for(int i=0;i<3;i++) bench(a,b,i,100,0);
            for(int r=1;r<=3;r++) for(int j=0;j<3;j++) bench(a,b,(r+j-1)%3,1000,r);
            a.crash(); b.crash();
            assertEquals(0,b.start()); assertEquals(0,a.start());
            both(a,b,STATE,0);
            for(Node node:Arrays.asList(a,b)) assertEquals(id,node.call(10,id));
            System.out.println("REOPEN pending=0/0 matched="+id+" per side");
        }
        // 私有筛选函数只使用传入的成员表。跳过构造器，避免启动真实 TokenStore。
        ClusterHealthImpl health=mock(ClusterHealthImpl.class, CALLS_REAL_METHODS);
        assertTrue(candidate(health,0));
        assertFalse(candidate(health,1));
        {
            fault(root,health,0,0,0,1,0);
            fault(root,health,1,1,1,0,0);
            fault(root,health,2,1,1,1,0);
            fault(root,health,3,1,1,0,1);
            fault(root,health,4,1,1,1,1);
            fault(root,health,5,0,1,1,1);
            fault(root,health,6,0,0,1,1);
            fault(root,health,7,1,1,1,1);
            fault(root,health,8,1,-1,0,-1);
            fault(root,health,9,1,0,1,0);
            fault(root,health,10,1,0,0,0);
        }
    }
    static Object locationOfDriver() { return org.h2.Driver.class.getProtectionDomain().getCodeSource().getLocation(); }
}
